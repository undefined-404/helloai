package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.CredentialsProvider;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskDeliveryStatePort;
import com.helloai.core.agent.port.TaskTimelinePort;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 子任务边界上的 git 收口（`GT-8` 合并 / `GT-12A` 前进 / `GT-12B` 发布）——<b>三个动作的唯一编排点</b>。
 *
 * <h2>★为什么三者必须挤在同一个方法里</h2>
 * <p>计划把触发点写成一句话：「合并触发点 = 子任务 {@code DONE} <b>且</b>审核通过，与发布时机同源——
 * <b>同一个闸门，两个出口</b>」。若把「合并」与「发布」各接一处（比如一个人接 {@code complete()}、
 * 另一个人接 {@code reviewApi}），最可能的形态是<b>只有一处补上了「审核通过」这个条件</b>——
 * 另一处变成「子任务 DONE 就干」，于是未过审代码立刻进 {@code t{taskId}} / 立刻上远端，
 * 下游 agent clone 即得，<b>审核等于不存在</b>。而这一错误<b>不会报错</b>，只会让审核变成事后追认。</p>
 * <p>故本类只暴露 {@link #onSubTaskApproved}（审核通过）与 {@link #fastForwardWorkspace}
 * （reviewer 验证前取回）两个入口，且两者共用同一套「仓库在哪 / 基线是谁 / 失败怎么记」的判定。</p>
 *
 * <h2>★为什么失败不回退状态，而是挂人工标记</h2>
 * <p>{@code SubTaskStateMachine} 里 {@code DONE} 的出边是<b>空集</b>——{@code DONE → BLOCKED}
 * 不是合法迁移，调用它只会抛「非法状态转换」。这不是可以绕过的细节：{@code DONE} 是
 * 「交付已完成」的唯一事实，合并失败是<b>交付之后的搬运问题</b>，把它退回去等于声称「没交付」。</p>
 * <p>所以三条失败路径统一走 {@code manualIntervention}（不改状态、带可读原因、进时间线）。
 * <b>但「留个标记」本身不构成交付</b>：标记里必须写明「{@code t{taskId}} 当前<b>不含</b>本子任务
 * 的提交」，否则下一个读的人会以为合过了。</p>
 *
 * <h2>★两处有意<b>不</b>做的判断</h2>
 * <ul>
 *   <li><b>不</b>在「没有 git 载荷」时回退去按名字猜分支：载荷缺失说明该子任务不是 git 任务
 *       （或派发前置没写），猜一个 {@code helloai/t1-s2-a1} 去合并在仓库里不存在，会得到
 *       {@code SOURCE_MISSING}——看起来像「执行方没提交」，而归因方向完全错了。</li>
 *   <li><b>不</b>在合并失败后继续发布：任务分支还没包含这次产出，把旧的任务分支推上远端
 *       只会让外部 agent 拿到更旧的代码，而报告说「已发布」。</li>
 * </ul>
 */
@Component
public class GitBoundarySyncService {

    private static final Logger log = LoggerFactory.getLogger(GitBoundarySyncService.class);

    /** 人工介入原因码（合并失败 / 发布失败 / 前进受阻，三条分开便于统计与处置）。 */
    public static final String REASON_MERGE_FAILED = ManualInterventionReasons.GIT_MERGE_FAILED;
    public static final String REASON_PUBLISH_FAILED = ManualInterventionReasons.GIT_PUBLISH_FAILED;
    public static final String REASON_ADVANCE_BLOCKED = ManualInterventionReasons.GIT_WORKSPACE_ADVANCE_BLOCKED;
    /** 合并后结构化验收未通过（`GT-8`）；与下一项分开：前者要改代码，后者要修环境。 */
    public static final String REASON_ACCEPTANCE_FAILED = ManualInterventionReasons.GIT_ACCEPTANCE_FAILED;
    /** 合并后验收机因环境不满足未能执行（`GT-8`）：命令可能一次都没真正跑起来。 */
    public static final String REASON_ACCEPTANCE_ENV_UNAVAILABLE =
            ManualInterventionReasons.GIT_ACCEPTANCE_ENV_UNAVAILABLE;
    /** 代码类子任务未声明验收命令 ⇒ 拒绝发布（`GT-13①`，`D4`）。 */
    public static final String REASON_ACCEPTANCE_NOT_DECLARED =
            ManualInterventionReasons.GIT_ACCEPTANCE_NOT_DECLARED;
    /** 三 sha 断言不成立 ⇒ 拒绝发布（`GT-13②`）。 */
    public static final String REASON_DELIVERY_MISMATCH =
            ManualInterventionReasons.GIT_DELIVERY_MISMATCH;

    /**
     * 审计基线在 {@code task.context} 里的键（`GT-6` 要求「前进后必须重算基线」）。
     *
     * <p><b>为什么记在任务上下文而不是另开一张表</b>：它只有一个消费方（审计算基线的起点），
     * 且天然是「每任务一份」。加表要迁移 + 要处理历史任务缺行；记上下文是零迁移。</p>
     */
    public static final String KEY_AUDIT_BASE = "gitAuditBase";

    /**
     * 任务级「最近一次 git 发布结果」记账键（`GT-2` 第①层）。
     *
     * <p>值为 {@code {ok: boolean, at: ISO-8601, sha?: string}}：回收主通道据此判定
     * 「任务终态且已发布 ⇒ 可立即回收」。写方是审核链（发布成功后），读方是
     * {@code TaskStatePortAdapter}；<b>不是布尔键</b>——失败也要覆盖，否则「上次成功、本次失败」
     * 会被读成「已发布」。</p>
     */
    public static final String KEY_PUBLISHED = "gitPublished";

    private final GitProperties gitProperties;
    private final GitWorkspaceLocator workspaceLocator;
    private final GitRemoteGateway remoteGateway;
    private final GitMergeCoordinator mergeCoordinator;
    private final ExecutorBranchService branchService;
    private final SubTaskQueryPort subTaskQueryPort;
    private final SubTaskCommandPort subTaskCommandPort;
    private final TaskTimelinePort taskTimelinePort;
    private final AcceptanceVerifier acceptanceVerifier;
    private final GitTaskContextPort gitTaskContextPort;
    private final GitCredentialBindingService gitCredentialBindingService;
    /** `GT-15`：交付状态轴写口（经 agent.port 端口，避免 agent 反向依赖 task 域）。 */
    private final TaskDeliveryStatePort taskDeliveryStatePort;

    /** 测试 / 无绑定场景的兼容构造。 */
    public GitBoundarySyncService(GitProperties gitProperties,
                                  GitWorkspaceLocator workspaceLocator,
                                  GitRemoteGateway remoteGateway,
                                  GitMergeCoordinator mergeCoordinator,
                                  ExecutorBranchService branchService,
                                  SubTaskQueryPort subTaskQueryPort,
                                  SubTaskCommandPort subTaskCommandPort,
                                  TaskTimelinePort taskTimelinePort,
                                  AcceptanceVerifier acceptanceVerifier) {
        this(gitProperties, workspaceLocator, remoteGateway, mergeCoordinator, branchService,
                subTaskQueryPort, subTaskCommandPort, taskTimelinePort, acceptanceVerifier, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitBoundarySyncService(GitProperties gitProperties,
                                  GitWorkspaceLocator workspaceLocator,
                                  GitRemoteGateway remoteGateway,
                                  GitMergeCoordinator mergeCoordinator,
                                  ExecutorBranchService branchService,
                                  SubTaskQueryPort subTaskQueryPort,
                                  SubTaskCommandPort subTaskCommandPort,
                                  TaskTimelinePort taskTimelinePort,
                                  AcceptanceVerifier acceptanceVerifier,
                                  GitTaskContextPort gitTaskContextPort,
                                  GitCredentialBindingService gitCredentialBindingService,
                                  TaskDeliveryStatePort taskDeliveryStatePort) {
        this.gitProperties = gitProperties;
        this.workspaceLocator = workspaceLocator;
        this.remoteGateway = remoteGateway;
        this.mergeCoordinator = mergeCoordinator;
        this.branchService = branchService;
        this.subTaskQueryPort = subTaskQueryPort;
        this.subTaskCommandPort = subTaskCommandPort;
        this.taskTimelinePort = taskTimelinePort;
        this.acceptanceVerifier = acceptanceVerifier;
        this.gitTaskContextPort = gitTaskContextPort;
        this.gitCredentialBindingService = gitCredentialBindingService;
        this.taskDeliveryStatePort = taskDeliveryStatePort;
    }

    /**
     * 边界结论。
     *
     * @param outcome   发生了哪几件事
     * @param message   人可读摘要（进时间线 / 日志）
     * @param headSha   合并后的任务分支 tip / 前进后的工作区 HEAD（未变更为 {@code null}）
     * @param published 是否发布成功（未发布 / 失败为 false）
     */
    public record Result(Outcome outcome, String message, String headSha, boolean published) {

        /**
         * 是否<b>不需要人工处置</b>（不是「做成了」）。
         *
         * <p>{@link Outcome#NOTHING_TO_SYNC} 也算 ok：它是「执行方没交代码」这个<b>事实</b>，
         * 不是本链路的失败——合并/发布什么都没做，也没有任何东西留在错的状态上。
         * 把它算成失败会让调用方挂一条「合并失败」的人工标记，而那会把人送去查冲突或分支，
         * 真正该做的是去看那个子任务为什么没产出。</p>
         */
        public boolean ok() {
            return outcome == Outcome.NOT_GIT_TASK || outcome == Outcome.NOTHING_TO_SYNC
                    || outcome == Outcome.ALREADY_SYNCED || outcome == Outcome.MERGED_AND_PUBLISHED;
        }
    }

    /** 边界结论类型（每一种对应不同处置，不合并）。 */
    public enum Outcome {
        /** 不是 git 任务 / git 能力未启用 ⇒ 零副作用。 */
        NOT_GIT_TASK,
        /** 该子任务还没有提交（执行方未产出代码）⇒ 无可同步，不是失败。 */
        NOTHING_TO_SYNC,
        /** 合并 + 发布都成功。 */
        MERGED_AND_PUBLISHED,
        /** 之前已经合过且已发布（幂等重入）。 */
        ALREADY_SYNCED,
        /** 合并失败（冲突 / 源分支缺失 / 仓库问题）⇒ 已挂人工标记。 */
        MERGE_FAILED,
        /** 合并成功但发布失败（非快进 / 网络 / 凭证）⇒ 已挂人工标记。 */
        PUBLISH_FAILED,
        /**
         * 合并成功，但合并后的<b>结构化验收命令未通过</b> ⇒ <b>不发布</b>，已挂人工标记（`GT-8`）。
         *
         * <p>与 {@link #PUBLISH_FAILED} 分开：这一档的分支已经在本地前进，只是没推出去；
         * 那一档是推送本身失败。两者的处置不同（前者要改代码或改验收命令，后者要查网络 / 凭证）。</p>
         */
        ACCEPTANCE_FAILED,
        /**
         * 合并成功，但验收机的<b>运行环境不满足</b>（沙箱未启用 / 规格不存在 / cwd 不在 / 超时）
         * ⇒ 不发布，已挂人工标记（`GT-8`）。
         *
         * <p><b>为什么不与 {@link #ACCEPTANCE_FAILED} 合并</b>：这一档是平台侧问题，
         * 命令可能一次都没真正跑起来。合并二者会让「镜像里没有 mvn」被记成「代码不合格」，
         * 于是真正要改的代码问题会被这片噪声淹掉。</p>
         */
        ACCEPTANCE_ENV_UNAVAILABLE,
        /**
         * 合并成功，但<b>代码类子任务没有可执行的验收命令</b> ⇒ 不发布，已挂人工标记（`GT-13`）。
         *
         * <p>与 {@link #ACCEPTANCE_FAILED} 分开：那条是「验了没过」，这条是「根本没验」；
         * 与 {@link #ACCEPTANCE_ENV_UNAVAILABLE} 也分开：平台没缺任何东西，缺的是声明。
         * 处置动作是补 {@code acceptanceCommand} / {@code verifiesCode}，不是改代码或修镜像。</p>
         */
        ACCEPTANCE_NOT_DECLARED,
        /**
         * 合并成功，但<b>三 sha 断言不成立</b> ⇒ 不发布，已挂人工标记（`GT-13②`）。
         *
         * <p>与 {@link #ACCEPTANCE_FAILED} 分开：那条是「命令跑了没过」，这条是「要发布的东西
         * 不是验过的那一个」（验收后分支被推进 / 审核提交不缺失 / 不在祖先链上）。
         * 【注意：本档**不回退**任务分支】——tip 前移可能来自别人的提交，HARD reset 会把它们
         * 一起丢掉；处置是先查任务分支上多了谁的提交。</p>
         */
        DELIVERY_MISMATCH
    }

    // ------------------------------------------------------------------ 闸门：DONE 且审核通过

    /**
     * 子任务审核通过后的边界收口：<b>先合进任务分支，再发布到远端</b>。
     *
     * <p><b>★调用前置不可放宽</b>：本方法只在「子任务 {@code DONE} <b>且</b>审核通过」后调用。
     * 调用方若把触发点前移到「执行方说做完了」，未过审代码会直接进 {@code t{taskId}} 并被发布，
     * 下游 agent clone 即得——审核退化成事后追认，且<b>不报错</b>。</p>
     *
     * <p><b>幂等</b>：重复调用（重派后的二次通过、补偿扫描）不会产生重复合并
     * （{@link GitMergeCoordinator} 返回 {@code ALREADY_MERGED}）也不会重复发布
     * （{@code UP_TO_DATE} 算成功）。</p>
     *
     * @param subTaskId 子任务 ID
     * @return 结论（不抛异常：失败已记入人工标记与时间线）
     */
    /**
     * review 前把外部执行者分支取回到 exec clone 并更新工作区（`GT-9`）。
     *
     * <p><b>为什么必须在 review 前做</b>：外部 agent 的提交只在远端；平台 exec clone 里
     * 只有派发时落在 base 的占位分支。不复验前取回，{@code acceptanceCommand} 会在
     * 一份没有执行者改动的目录里失败，而代码本身可能是合格的。</p>
     *
     * <p><b>为什么覆盖本地 ref 是安全的</b>：这里只操作 {@code exec/s{sid}/repo} 这份
     * review 副本；外部 agent 从不在平台侧写它。任务分支与平台仓不走本方法。</p>
     *
     * @param subTaskId 子任务 ID
     * @return 取回结论；失败时调用方按「环境不可用」处理，不把缺文件判成代码不合格
     */
    public GitRemoteGateway.BranchFetchResult syncExecutorBranchForReview(Long subTaskId) {
        if (subTaskId == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "subTaskId 为空");
        }
        if (!gitProperties.isEnabled()) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "git 能力未启用");
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "子任务不存在: " + subTaskId);
        }
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context() == null ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "子任务没有 git 派发载荷");
        }
        if (!GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "源分支不是执行者分支，拒绝取回: " + payload.branchName());
        }
        Path execRepo = workspaceLocator.execRepoDir(subTask.taskId(), subTaskId);
        if (execRepo == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "定位不到执行方 review 副本: exec/s" + subTaskId);
        }
        GitRemoteGateway.BranchFetchResult fetched =
                remoteGateway.fetchBranchForReviewFromRemote(execRepo, payload.repoUrl(), payload.branchName());
        if (!fetched.ok()) {
            log.warn("review 前取回外部执行者分支失败: subTaskId={}, branch={}, status={}, msg={}",
                    subTaskId, payload.branchName(), fetched.status(), fetched.message());
            return fetched;
        }
        try (Git git = Git.open(execRepo.toFile())) {
            // fetch 只更新 ref；工作区必须同步到该提交，否则复验/规范守卫看到的仍是 base。
            git.reset().setMode(ResetType.HARD)
                    .setRef("refs/heads/" + payload.branchName()).call();
        } catch (Exception e) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "取回后更新 review 工作区失败: " + e.getMessage());
        }
        log.info("review 前已取回外部执行者分支: subTaskId={}, branch={}, sha={}",
                subTaskId, payload.branchName(), fetched.sha());
        return fetched;
    }

    public Result onSubTaskApproved(Long subTaskId) {
        if (subTaskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "subTaskId 为空，跳过 git 收口", null, false);
        }
        if (!gitProperties.isEnabled()) {
            return new Result(Outcome.NOT_GIT_TASK, "git 能力未启用（helloai.git.enabled=false）", null, false);
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务不存在: " + subTaskId, null, false);
        }
        Long taskId = subTask.taskId();
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context() == null ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            // 非 git 任务（或派发前置没写载荷）：<b>不猜分支</b>，零副作用
            return new Result(Outcome.NOT_GIT_TASK,
                    "子任务没有 git 派发载荷，按非 git 任务跳过合并与发布", null, false);
        }
        if (taskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务未挂任务，无法定位任务分支", null, false);
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            String message = "无法定位任务仓库目录（git 未开 / 未配 workspace-root / taskId 为空）: taskId=" + taskId;
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
            return new Result(Outcome.MERGE_FAILED, message, null, false);
        }

        String taskBranch = BranchNaming.task(taskId);
        // ★形态判据前移（GT-9 取回链路引入）：不合形态的分支名一律不进「取回」这一步。
        //   判据本体仍只有一份（`GitPublishPolicy.isExecutorBranch`），此处只是把它的
        //   **位置**从合并入口提前到取回入口——两处写两套字符串规则才会分叉（判据 4）。
        //
        //   为什么必须提前：取回会真的写 `refs/heads/{branchName}`（见 fetchBranch）。
        //   若名字是任务分支形态（`helloai/t42`），取回动作就会在本来不该有本地 ref 的位置
        //   造出一条，把「源分支存在与否」这个前提**改掉**，让下游那道形态校验从
        //   「不存在且形态非法」变成「存在但形态非法」——不止语义绕远，还白跑一次网络 IO，
        //   且留下一个不该存在的本地 ref（任务分支恒由平台独占写）。
        if (!GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            String message = "源分支不是执行者分支，不取回也不合并: " + payload.branchName()
                    + "（只允许 helloai/t{..}-s{..}-a{n} 形态；任务分支之间不合并）"
                    + "；★" + taskBranch + " 当前不含本子任务的提交";
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message,
                    "sourceBranch", payload.branchName(), "taskBranch", taskBranch));
            return new Result(Outcome.MERGE_FAILED, message, null, false);
        }
        // ★GT-8 丙形态：载荷带 workDir ⇒ 这个子任务的提交在**执行方独立 clone** 里，平台仓还看不见它。
        //   不先搬过来，merge 会返回 SOURCE_MISSING（「执行方没提交」），而归因完全错——
        //   它确实提交了，只是提交在另一个仓库。搬失败同样不能继续 merge（那样报的还是「未提交」）。
        if (payload.workDir() != null) {
            Path execRepo = workspaceLocator.execRepoDir(taskId, subTaskId);
            if (execRepo == null) {
                String message = "载荷声明了执行方工作目录但定位不到目录（exec/s" + subTaskId
                        + "）: taskId=" + taskId;
                markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message,
                        "sourceBranch", payload.branchName()));
                return new Result(Outcome.MERGE_FAILED, message, null, false);
            }
            GitMergeCoordinator.FetchResult fetched =
                    mergeCoordinator.fetchFrom(repoDir, execRepo, payload.branchName());
            if (!fetched.ok()) {
                // 两条不同的原因必须分开说：源仓里根本没这条分支（执行方真的没提交）
                // vs 搬运本身失败（refspec / 权限 / 对象缺失）。合成一句话会把人送去查错方向。
                boolean sourceAbsent = !execRepo.toFile().isDirectory();
                String message = (sourceAbsent
                        ? "执行方工作区不存在，无法取回提交（执行方可能未产码）: " + execRepo
                        : "从执行方工作区取回提交失败（平台仓仍未包含本子任务的提交）: ")
                        + "；★" + taskBranch + " 当前不含本子任务的提交；原因: " + fetched.message();
                markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                        "message", message,
                        "sourceBranch", payload.branchName(),
                        "execRepo", execRepo.toString(),
                        "fetchDetail", fetched.message()));
                return new Result(Outcome.MERGE_FAILED, message, null, false);
            }
            log.info("已取回执行方提交，准备合并: subTaskId={}, branch={}, sha={}",
                    subTaskId, payload.branchName(), fetched.sha());
        } else {
            // ★外部 agent 路径（`GT-9`）：提交**只在远端**，平台侧从来没有过这条本地分支。
            //   上面那条分支处理的是「执行方在本地独立 clone 里提交」（内部 LLM），
            //   而外部 agent 在自己机器上 push —— 不把它取回本地，doMerge 会返回
            //   SOURCE_MISSING，那个 status 的含义是「执行方没提交」，与事实完全相反，
            //   且报告会把它记成「这条没交代码」。故此处必须先取回再合并。
            GitRemoteGateway.BranchFetchResult fetched =
                    remoteGateway.fetchBranch(repoDir, payload.branchName());
            if (!fetched.ok()) {
                // 区分「远端确实没有这条分支」与「取回过程失败」：前者是执行方真的没提交，
                // 后者是网络/凭证/权限。合成一句话会把人送去查错方向，而两者处置完全不同。
                // ★用状态位判，不匹配文案：远端缺 ref 时 JGit 抛 TransportException，
                //   文案与「已成功 fetch 但无跟踪 ref」那条路径完全不同（详见 BranchFetchResult）。
                if (fetched.remoteAbsent()) {
                    // 不是失败，但确实没东西可同步 —— 单独一类，别记成「合并出错」
                    return new Result(Outcome.NOTHING_TO_SYNC,
                            "执行者分支在远端也不存在，无可合并（执行方未提交）: " + payload.branchName(),
                            null, false);
                }
                String message = "取回执行者分支失败（平台仓仍未包含本子任务的提交）"
                        + "；★" + taskBranch + " 当前不含本子任务的提交；原因: " + fetched.message();
                markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                        "message", message,
                        "sourceBranch", payload.branchName(),
                        "fetchStatus", fetched.status().name()));
                return new Result(Outcome.MERGE_FAILED, message, null, false);
            }
            log.info("已从远端取回执行者分支，准备合并: subTaskId={}, branch={}, status={}, sha={}",
                    subTaskId, payload.branchName(), fetched.status(), fetched.sha());
        }
        // ★GT-13④：合并 → 验收 → 发布整体纳入同一把任务锁。只锁合并的话，T1 跑验收期间
        //   （默认最长 300s）T2 可以推进任务分支，于是「验的」与「发的」交叉——这正是
        //   三 sha 闸门要拦的窗口，而锁本身应当先把它关小。代价是同任务后续审批排队，
        //   属用串行换确定性，不是性能缺陷。
        return mergeCoordinator.withTaskLock(taskId,
                () -> mergeVerifyPublish(subTaskId, taskId, subTask, payload, repoDir, taskBranch));
    }

    /** 锁内段：合并 → 验收 → 三 sha → 发布（`GT-13④`）。失败按档回退 / 挂人工标记，不抛异常。 */
    private Result mergeVerifyPublish(Long subTaskId, Long taskId, SubTaskSnapshot subTask,
                                      GitDispatchPayload payload, Path repoDir, String taskBranch) {
        moveDeliveryStateQuietly(taskId, DeliveryState.INTEGRATING, "git_merge_start");
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("repoUrl", payload.repoUrl());
        evidence.put("baseSha", payload.baseSha());
        evidence.put("candidateSha", null);
        evidence.put("verifiedSha", null);
        evidence.put("reviewedSha", null);
        evidence.put("publishedSha", null);
        evidence.put("acceptanceCommand", null);
        evidence.put("exitCode", null);
        evidence.put("env", null);
        evidence.put("durationMs", null);
        // 待 B4-2 / 审核运行表接入：当前无稳定来源，不编造、不用 agentId 顶替
        evidence.put("reviewRunId", null);
        evidence.put("publishedAt", null);
        evidence.put("reason", null);

        GitMergeCoordinator.Result merged = mergeCoordinator.mergeExecutorIntoTask(
                repoDir, payload.branchName(), taskBranch, taskId);
        if (!merged.ok()) {
            if (merged.status() == GitMergeCoordinator.Status.SOURCE_MISSING) {
                // 执行方没提交任何东西：不是失败，但也确实没东西可同步。
                // 单独一类，否则「没交代码」会被记成一次「合并出错」
                return completeWithEvidence(taskId, evidence, new Result(Outcome.NOTHING_TO_SYNC,
                        "执行者分支不存在，无可合并（执行方未提交）: " + payload.branchName(), null, false));
            }
            String message = "合并执行者分支到任务分支失败（status=" + merged.status() + "）: "
                    + merged.message() + "；★" + taskBranch + " 当前不含本子任务的提交";
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                    "message", message,
                    "sourceBranch", payload.branchName(),
                    "taskBranch", taskBranch,
                    "mergeStatus", merged.status().name()));
            return completeWithEvidence(taskId, evidence, new Result(Outcome.MERGE_FAILED, message, null, false));
        }
        evidence.put("reviewedSha", merged.sourceSha());

        // ★合并成功后才发布：顺序不可颠倒。先发布再合并的话，推上去的是「上一个子任务的产出」，
        //   而报告会说「已发布」——远端拿到的比它以为的旧一代。
        // ★GT-8：验收机插在「合并 → 发布」之间，而不是发布之后。已推送的远端 ref 收不回来
        //   （写者切分只保证平台是唯一写者，不保证外部 agent 没拉走），所以「推上去再撤回」
        //   是一个做不到的操作。验收不过就不推，远端保持干净，无需回滚。
        // ★GT-13：能否发布不再由验收结论单独决定，还要看子任务性质（代码档 / 文档档）。
        //   同一条「没有命令」，对文档是合法结论、对代码是缺陷——判定必须两者都看到。
        Map<String, Object> context = subTask.context();
        AcceptanceCommand command = AcceptanceCommand.parse(
                context == null ? null : context.get(AcceptanceCommand.CONTEXT_KEY));
        AcceptanceKind kind = resolveAcceptanceKind(context);
        // ★GT-13②：expectedSha = 本次合并后的任务分支 tip。验收结论把它作为 verifiedSha 带出，
        //   发布前再与「发布时的实际 tip」比对——验收之后分支若被推进，就拒绝发布。
        moveDeliveryStateQuietly(taskId, DeliveryState.VERIFYING, "git_acceptance_verify");
        AcceptanceVerifier.Result acceptance = acceptanceVerifier.verify(
                taskId, subTaskId, command, kind, merged.mergedSha());
        evidence.put("verifiedSha", acceptance.verifiedSha());
        evidence.put("acceptanceCommand", acceptance.command());
        evidence.put("exitCode", acceptance.exitCode());
        recordAcceptance(taskId, subTaskId, acceptance, merged.mergedSha());
        PublishGate.Decision gate = PublishGate.judge(acceptance, kind,
                command != null && command.effectiveVerifiesCode());
        if (!gate.publishable()) {
            // 三类分开记：改代码 / 补声明 / 查环境，处置动作与成本各不相同。
            // 合成一句会把人送去查错方向，而三种情形的处置成本差一个数量级。
            String reason;
            Outcome outcome;
            String next;
            switch (gate.blockReason()) {
                case FAILED -> {
                    reason = REASON_ACCEPTANCE_FAILED;
                    outcome = Outcome.ACCEPTANCE_FAILED;
                    next = "需修正代码或调整验收命令后重试";
                }
                case NOT_DECLARED -> {
                    reason = REASON_ACCEPTANCE_NOT_DECLARED;
                    outcome = Outcome.ACCEPTANCE_NOT_DECLARED;
                    next = "代码类子任务必须显式声明 acceptanceCommand 后才能发布（勘察类命令写 verifiesCode=false）";
                }
                default -> {
                    reason = REASON_ACCEPTANCE_ENV_UNAVAILABLE;
                    outcome = Outcome.ACCEPTANCE_ENV_UNAVAILABLE;
                    next = "属平台侧环境问题，非代码不合格";
                }
            }
            // ★GT-13④：验收失败 ⇒ 任务分支回退到本次合并前 tip（工作区一起 HARD reset），
            //   否则这一版未过闸的合并会留在本地，下一次验收 / 合并看到的是脏基线。
            Map<String, Object> detail = new HashMap<>(Map.of(
                    "taskBranch", taskBranch,
                    "acceptanceStatus", acceptance.status().name(),
                    "acceptanceCmd", acceptance.command() == null ? "" : acceptance.command(),
                    "exitCode", acceptance.exitCode() == null ? "" : String.valueOf(acceptance.exitCode()),
                    "mergedSha", merged.mergedSha() == null ? "" : merged.mergedSha(),
                    "gateReason", gate.blockReason().name()));
            String rollbackNote = rollbackAfterFailure(detail, repoDir, taskBranch, merged);
            String message = "合并成功（" + merged.mergedSha() + "）但发布闸门拒绝发布（"
                    + acceptance.status() + "）：" + gate.message()
                    + "；★远端 " + taskBranch + " 不含本子任务的提交" + rollbackNote + "；" + next;
            detail.put("message", message);
            markManual(subTaskId, reason, detail);
            return completeWithEvidence(taskId, evidence, new Result(outcome, message, merged.mergedSha(), false));
        }

        // ★GT-13②：三 sha 断言。用**发布时重新读取**的 tip 判等值，不看 mergedSha 缓存——
        //   锁已覆盖全程，这里不是为了防并发合并，而是把断言本身留下（锁是本批的保证，
        //   断言是证据；`GT-15` 候选集成后锁会换形态，断言仍在）。
        String tipNow = refSha(repoDir, taskBranch);
        boolean reviewedAncestor = mergeCoordinator.isAncestor(
                repoDir, merged.sourceSha(), tipNow);
        DeliveryShaGate.Decision shaGate = DeliveryShaGate.judge(
                acceptance.verifiedSha(), merged.sourceSha(), tipNow, reviewedAncestor,
                // ★复核补（2026-12-13）：PASSED 表示命令确实跑过并成功 ⇒ 必须有 verifiedSha。
                //   原实现没有这一入参，「PASSED 但 sha 为空」会掉进文档档跳过分支（fail-open）。
                acceptance.status() == AcceptanceVerifier.Status.PASSED);
        if (!shaGate.publishable()) {
            // ★本档**不回退**：tip 前移可能来自别人的提交，HARD reset 会把它们一起丢掉。
            Map<String, Object> detail = new HashMap<>(Map.of(
                    "taskBranch", taskBranch,
                    "verifiedSha", acceptance.verifiedSha() == null ? "" : acceptance.verifiedSha(),
                    "reviewedSha", merged.sourceSha() == null ? "" : merged.sourceSha(),
                    "tipSha", tipNow == null ? "" : tipNow,
                    "mergedSha", merged.mergedSha() == null ? "" : merged.mergedSha(),
                    "gateReason", shaGate.blockReason().name()));
            String message = "合并成功（" + merged.mergedSha() + "）但三 sha 断言不成立："
                    + shaGate.message() + "；★远端 " + taskBranch + " 不含本子任务的提交"
                    + "；需先查任务分支上多了谁的提交";
            detail.put("message", message);
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, detail);
            return completeWithEvidence(taskId, evidence, new Result(Outcome.DELIVERY_MISMATCH, message, merged.mergedSha(), false));
        }

        GitRemoteGateway.PublishResult published =
                remoteGateway.publish(repoDir, taskBranch, boundProvider(taskId));
        if (!published.ok()) {
            Map<String, Object> detail = new HashMap<>(Map.of(
                    "taskBranch", taskBranch,
                    "publishStatus", published.status().name(),
                    "mergedSha", merged.mergedSha() == null ? "" : merged.mergedSha()));
            // ★GT-13④：发布失败同样回退本地（远端未更新，本地留着这一版会让你以为「差一次重推」）
            String rollbackNote = rollbackAfterFailure(detail, repoDir, taskBranch, merged);
            String message = "任务分支已合并（" + merged.mergedSha() + "）但发布失败（status="
                    + published.status() + "）: " + published.message()
                    + "；★远端 " + taskBranch + " 尚未包含本子任务的提交" + rollbackNote;
            detail.put("message", message);
            markManual(subTaskId, REASON_PUBLISH_FAILED, detail);
            return completeWithEvidence(taskId, evidence, new Result(Outcome.PUBLISH_FAILED, message, merged.mergedSha(), false));
        }

        recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_BOUNDARY_SYNCED,
                Map.of("taskBranch", taskBranch,
                        "sourceBranch", payload.branchName(),
                        "mergedSha", merged.mergedSha() == null ? "" : merged.mergedSha(),
                        "mergeStatus", merged.status().name(),
                        "publishStatus", published.status().name())) ;
        boolean alreadyMerged = merged.status() == GitMergeCoordinator.Status.ALREADY_MERGED
                && published.status() == GitRemoteGateway.PublishStatus.UP_TO_DATE;
        String message = "合并 " + payload.branchName() + " → " + taskBranch
                + "（" + merged.status() + "，" + merged.mergedSha() + "），发布 " + published.status();
        log.info("git 子任务边界收口完成: subTaskId={}, {}", subTaskId, message);
        evidence.put("publishedSha", tipNow);
        evidence.put("publishedAt", OffsetDateTime.now().toString());
        return completeWithEvidence(taskId, evidence, new Result(
                alreadyMerged ? Outcome.ALREADY_SYNCED : Outcome.MERGED_AND_PUBLISHED,
                message, merged.mergedSha(), true));
    }

    /** 交付状态推进：best-effort，失败只告警，不影响 git 结论输出。 */
    private void moveDeliveryStateQuietly(Long taskId, DeliveryState target, String reason) {
        if (taskDeliveryStatePort == null || taskId == null) {
            return;
        }
        try {
            taskDeliveryStatePort.moveIfRequired(taskId, target, reason);
        } catch (Exception e) {
            log.warn("推进交付状态失败（不阻断 git 收口）: taskId={}, target={}, reason={}, err={}",
                    taskId, target, reason, e.getMessage());
        }
    }

    /**
     * 收口证据包：在任务锁内一次覆盖写 `task.context.gitDelivery`，并返回原始结论。
     *
     * <p>失败时 `reason` 取 outcome 名，成功发布时为 null；写入用独立事务 `REQUIRES_NEW`，
     * 避免与业务失败一起回滚。</p>
     */
    private Result completeWithEvidence(Long taskId, Map<String, Object> evidence, Result result) {
        if (evidence != null && result != null) {
            evidence.put("reason", result.published() ? null : result.outcome().name());
            writeDeliveryEvidence(taskId, evidence);
        }
        return result;
    }

    /** 覆盖写 `task.context.gitDelivery`（固定键完整，缺失项显式写 null）。 */
    private void writeDeliveryEvidence(Long taskId, Map<String, Object> evidence) {
        if (gitTaskContextPort == null || taskId == null || evidence == null) {
            return;
        }
        try {
            gitTaskContextPort.patchContextInNewTx(taskId,
                    Map.of(TaskContextKeys.GIT_DELIVERY, new LinkedHashMap<>(evidence)));
        } catch (Exception e) {
            log.warn("写入交付证据包失败（不阻断 git 收口）: taskId={}, err={}", taskId, e.getMessage());
        }
    }

    /**
     * 验收 / 发布失败后把任务分支回退到本次合并前 tip（`GT-13④`）。
     *
     * <p><b>回退目标为什么是 {@code preMergeSha} 而不是 {@code baseSha}</b>：同任务前面已通过的
     * 子任务提交不能被一起丢掉；首个子任务失败时两者相等。任务分支在本次合并前不存在时
     * 没有基线，跳过并在 detail 里写明（{@code rollback=SKIPPED_NO_BASELINE}），
     * 不给一个看起来成功实则没做的结果。</p>
     *
     * <p><b>为什么把明细写进 {@code manualIntervention.detail}</b>：`GT-13` 期间不新增列——
     * 避免与 `GT-15` 的交付证据包两次迁移。代价是人工清除标记时明细丢失，持久审计在
     * `GT-15` 统一落 {@code task.delivery_evidence}；此取舍不得被当成「已落库」。</p>
     *
     * @return 追加到消息末尾的人可读回退说明
     */
    private String rollbackAfterFailure(Map<String, Object> detail, Path repoDir,
                                        String taskBranch, GitMergeCoordinator.Result merged) {
        detail.put("rolledBackFrom", merged.mergedSha() == null ? "" : merged.mergedSha());
        if (merged.preMergeSha() == null || merged.preMergeSha().isBlank()) {
            detail.put("rollback", "SKIPPED_NO_BASELINE");
            return "；本次合并前任务分支不存在，无回退基线（未回退）";
        }
        GitMergeCoordinator.RollbackResult rollback =
                mergeCoordinator.rollbackTaskBranch(repoDir, taskBranch, merged.preMergeSha());
        detail.put("rollbackTo", merged.preMergeSha());
        detail.put("rollbackOk", rollback.ok());
        detail.put("rollbackDetail", rollback.message());
        return rollback.ok()
                ? "；任务分支已回退到 " + merged.preMergeSha()
                : "；★任务分支回退失败（" + rollback.message() + "），需人工处理";
    }

    /** 读 ref sha（{@code GT-13②} 发布前重读 tip；失败 ⇒ null，由闸门 fail-close）。 */
    private String refSha(Path repoDir, String branch) {
        try {
            return branchService.refSha(repoDir, branch).orElse(null);
        } catch (ExecutorBranchService.BranchCreateException e) {
            log.warn("读取分支 sha 失败（三 sha 闸门将 fail-close）: branch={}, err={}",
                    branch, e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ GT-12A：reviewer 验证前取回

    /**
     * 把平台工作区前进到远端任务分支（`GT-12A`，<b>reviewer 验证的前置</b>）。
     *
     * <h3>为什么必须在 reviewer 之前做</h3>
     * <p>外部 agent 的提交只在远端，平台侧没有副本。缺这一步时 reviewer 看到「一行没改」
     * 然后判「这条没做」——<b>看起来完全像 agent 没干活</b>，且不报错，极难归因。</p>
     *
     * <h3>三条顺序不可颠倒</h3>
     * <p>{@code fetch} → 判工作区是否干净 → 仅快进。先查脏再 fetch 会漏掉「fetch 期间别人又推了」；
     * 先前进再查脏已经晚了（前进的 merge 可能已覆盖未提交改动，且<b>取决于文件是否被触及</b>，
     * 一半场合不报错）。脏就 {@code BLOCKED} 并带原因——<b>不自动 stash</b>，那会让
     * 「上次执行的产物去哪了」不可归因。</p>
     *
     * <h3>前进后必须重算审计基线</h3>
     * <p>基线是「前进后的 {@code t{taskId}} HEAD」，不是前进前的缓存值。用旧基线比新工作区，
     * 会把<b>别人的提交算成这个 agent 的改动</b>——报告会多出一批不属于它的改动，而它自己的
     * 改动反而被淹没。故前进成功后把新 HEAD 从 {@link Result#headSha()} 交给调用方，
     * 由调用方写进 {@code task.context}（<b>本类不跨域写库</b>，见 {@link #KEY_AUDIT_BASE}）。</p>
     *
     * @param taskId 任务 ID
     * @return 结论；{@code ok()} 为 false 时调用方应把该子任务置 {@code BLOCKED}（review 期）
     */
    public Result fastForwardWorkspace(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return new Result(Outcome.NOT_GIT_TASK, "未启用 git 或无 taskId，跳过工作区前进", null, false);
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return new Result(Outcome.NOT_GIT_TASK,
                    "无法定位任务仓库目录（未配 workspace-root？）: taskId=" + taskId, null, false);
        }
        String taskBranch = BranchNaming.task(taskId);
        String merged;
        try {
            merged = branchService.refSha(repoDir, taskBranch).orElse(null);
        } catch (ExecutorBranchService.BranchCreateException e) {
            return new Result(Outcome.MERGE_FAILED, "读取任务分支失败: " + e.getMessage(), null, false);
        }
        if (merged == null) {
            // 任务分支还不存在（一个子任务都没合过）⇒ 没有远端可前进的东西
            return new Result(Outcome.NOTHING_TO_SYNC,
                    "任务分支尚不存在，无需前进: " + taskBranch, null, false);
        }
        CredentialsProvider override = boundProvider(taskId);
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return new Result(Outcome.MERGE_FAILED,
                    "前进前 fetch 失败（reviewer 将看到旧代码）: " + fetched.message(), null, false);
        }
        if (remoteGateway.hasUncommittedChanges(repoDir)) {
            // 不 stash、不丢弃：有未提交改动说明执行器可能还在写，或上次执行留下半成品
            return new Result(Outcome.MERGE_FAILED,
                    "平台工作区有未提交改动，拒绝快进（不自动 stash——那会让「上次执行的产物去哪了」"
                            + "不可归因）: dir=" + repoDir, null, false);
        }
        GitRemoteGateway.PublishResult advanced = remoteGateway.fastForwardTo(repoDir, taskBranch);
        if (!advanced.ok()) {
            return new Result(Outcome.MERGE_FAILED,
                    "工作区前进失败: " + advanced.message(), null, false);
        }
        // ★基线取的是「工作区 HEAD」，不是「任务分支 ref」：
        //   GT-12A 的产物是「reviewer / 沙箱能看到的那份工作区内容」，而审计工具比对的
        //   也正是工作区快照（WorktreeSnapshot）对 base。取分支 ref 会掩盖「分支前进了、
        //   工作区没跟上」这种半成品状态——那时二者不同，而差异恰恰是错的来源。
        String newHead;
        try {
            newHead = branchService.refSha(repoDir, "HEAD").orElse(null);
        } catch (ExecutorBranchService.BranchCreateException e) {
            newHead = null;
        }
        log.info("平台工作区已前进: taskId={}, branch={}, status={}, head={}",
                taskId, taskBranch, advanced.status(), newHead);
        return new Result(Outcome.ALREADY_SYNCED,
                "工作区已前进到 " + taskBranch + "（" + advanced.status() + "），审计基线应重算为 "
                        + newHead, newHead, false);
    }

    /** `G-060`：任务来源会话绑定的凭据；未绑定 / 测试构造 ⇒ null（回落全局）。 */
    private CredentialsProvider boundProvider(Long taskId) {
        if (gitCredentialBindingService == null || gitTaskContextPort == null || taskId == null) {
            return null;
        }
        try {
            java.util.Map<String, Object> context = gitTaskContextPort.findContext(taskId);
            if (context == null) {
                return null;
            }
            String repoUrl = RepoDeclaration.fromContext(context).repoUrl();
            Object raw = context.get("conversationId");
            if (repoUrl == null || raw == null) {
                return null;
            }
            Long conversationId = raw instanceof Number number
                    ? number.longValue() : Long.valueOf(String.valueOf(raw).trim());
            GitCredentialBindingService.Bound bound =
                    gitCredentialBindingService.resolve(conversationId, null, repoUrl);
            if (bound == null) {
                return null;
            }
            String username = bound.username() == null || bound.username().isBlank()
                    ? "oauth2" : bound.username().trim();
            return new UsernamePasswordCredentialsProvider(username, bound.token());
        } catch (Exception e) {
            log.warn("解析会话级 Git 凭证失败（工作区前进按全局处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    /**
     * 当前应使用的审计基线（`GT-6`）：优先取「前进后记账值」，没有则取任务分支 tip。
     *
     * <p><b>为什么需要两档</b>：记账值是「reviewer 审的那一刻看到的基线」，任务分支 tip 是
     * 「现在的」。两者在并发合并时会不同——而审计必须用<b>前者</b>，否则中途合进来的别人的
     * 提交会被算成本子任务的改动。</p>
     *
     * <p><b>为什么已记账值优先于实时 tip</b>：实时 tip 会在「本子任务审完之后、另一个子任务
     * 合进来」时前移，那时拿它当基线会把后者整批算成本子任务的产出。记账值冻结在前进那一刻，
     * 正好是 reviewer 看的那份代码。</p>
     *
     * @param taskId           任务 ID
     * @param recordedBase     调用方从 {@code task.context} 读到的记账值（可为 null）
     * @param fallbackBranch   取不到记账值时用的分支（一般是任务分支或执行者分支）
     * @return 基线 sha；都取不到 ⇒ {@code null}（调用方按「尚无基线」处理）
     */
    public String resolveAuditBase(Long taskId, String recordedBase, String fallbackBranch) {
        if (recordedBase != null && !recordedBase.isBlank()) {
            return recordedBase.trim();
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return null;
        }
        try {
            return branchService.refSha(repoDir, fallbackBranch).orElse(null);
        } catch (ExecutorBranchService.BranchCreateException e) {
            log.debug("读取审计兜底基线失败: taskId={}, branch={}, err={}",
                    taskId, fallbackBranch, e.getMessage());
            return null;
        }
    }

    /**
     * 预建远端任务分支（`GT-7`）——供 {@code confirmPlan} 后的异步 job 调用。
     *
     * <p><b>为什么把编排放在本类</b>：它要回答「用哪个仓库目录 / 基线是谁 / 失败挂哪个标记」，
     * 这三个问题与合并、发布是同一套。让 job 自己拼一遍，三处迟早在「基线取 HEAD 还是取载荷」
     * 上分叉。</p>
     *
     * <p><b>★本方法有网络 IO（fetch + push），因此只能在异步路径调用</b>：不得从
     * {@code confirmPlan} 等同步 HTTP 请求里调（`GT-7` 明文「不得内联进 confirmPlan」）。
     * 同步侧只允许读记账值，见 {@code GitRemoteBranchIntent}。</p>
     *
     * @param taskId 任务 ID
     * @param baseSha 基线 sha（任务声明或仓库当前 HEAD 的记账值）；{@code null} ⇒ 取仓库 HEAD
     * @return 结论（不抛异常）
     */
    public GitRemoteGateway.CreateBranchResult ensureRemoteTaskBranch(Long taskId, String baseSha) {
        return ensureRemoteTaskBranch(taskId, baseSha, null);
    }

    /** 带凭据覆盖的建分支（`G-060`）。 */
    public GitRemoteGateway.CreateBranchResult ensureRemoteTaskBranch(
            Long taskId, String baseSha, org.eclipse.jgit.transport.CredentialsProvider override) {
        if (taskId == null) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED, "taskId 为空");
        }
        if (!gitProperties.isEnabled()) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED,
                    "git 能力未启用（helloai.git.enabled=false）");
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED,
                    "无法定位任务仓库目录（检查 SANDBOX_VOLUME_WORKSPACE_ROOT）: taskId=" + taskId);
        }
        String startSha = baseSha;
        if (startSha == null || startSha.isBlank()) {
            try {
                startSha = branchService.refSha(repoDir, "HEAD").orElse(null);
            } catch (ExecutorBranchService.BranchCreateException e) {
                return GitRemoteGateway.CreateBranchResult.of(
                        GitRemoteGateway.CreateBranchStatus.FAILED,
                        "读取仓库 HEAD 失败: " + e.getMessage());
            }
        }
        return remoteGateway.createRemoteBranch(repoDir, BranchNaming.task(taskId), startSha, override);
    }

    // ------------------------------------------------------------------ 内部

    /** 挂人工介入标记（不改状态——{@code DONE} 无出边，见类注释）。 */
    private void markManual(Long subTaskId, String reason, Map<String, Object> extra) {
        Map<String, Object> payload = new HashMap<>(extra);
        payload.putIfAbsent("action", switch (reason) {
            case REASON_MERGE_FAILED -> "人工确认是否重试合并：修正冲突 / 补建分支后重新调用边界收口";
            case REASON_PUBLISH_FAILED -> "人工确认远端状态：远端可能已前进，需先取回再重投";
            case REASON_ACCEPTANCE_FAILED -> "人工确认代码或验收命令：修正后重新审核，或由人工裁定放行";
            case REASON_ACCEPTANCE_ENV_UNAVAILABLE -> "人工确认验收环境（镜像 / 规格 / cwd），修好后重新审核";
            case REASON_ACCEPTANCE_NOT_DECLARED -> "补齐 acceptanceCommand（勘察类命令写 verifiesCode:false）后重新审核，或由人工裁定放行";
            case REASON_DELIVERY_MISMATCH -> "人工核对任务分支：确认验收后是否被推进、审核提交是否在选择历史中，再决定重新审核或裁定放行";
            default -> "人工确认工作区状态：清理未提交改动后重试前进";
        });
        subTaskCommandPort.markManualIntervention(subTaskId, reason, payload);
    }

    /**
     * 从 {@code sub_task.context} 解析验收类型（`GT-13①`）。
     *
     * <p><b>读声明键，不读 V125 列</b>：列经 {@code AcceptanceKind.parse} 落库后，缺失 / 非法值
     * 统一回落 {@code AUTOMATED}——列里分不出「没声明」与「显式 AUTOMATED」，而这正是发布闸门
     * 要区分的两档。键缺失 ⇒ {@code parse(null)} = {@code AUTOMATED}（代码档，fail-close）。</p>
     */
    private static AcceptanceKind resolveAcceptanceKind(Map<String, Object> context) {
        Object declared = context == null
                ? null : context.get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
        return AcceptanceKind.parse(declared instanceof String text ? text : null);
    }

    /** 时间线（best-effort：失败只 debug，绝不影响 git 结果）。 */
    private void recordTimeline(Long taskId, Long subTaskId, TimelineEventCode code,
                                Map<String, Object> payload) {
        try {
            taskTimelinePort.recordEvent(taskId, subTaskId, code.code(), AgentRole.SYSTEM, null,
                    new HashMap<>(payload));
        } catch (Exception e) {
            log.debug("记录 git 边界事件失败: taskId={}, subTaskId={}, code={}, err={}",
                    taskId, subTaskId, code, e.getMessage());
        }
    }

    /**
     * 落一条「验收已执行」时间线（`GT-8`）。
     *
     * <p><b>为什么不复用 {@code GIT_BOUNDARY_SYNCED}</b>：那条只在「合并 <b>且</b>发布都成功」时记，
     * 而验收结论恰恰要在<b>未发布</b>时被看到——否则「验收没过所以没发布」在时间线上表现为
     * 「什么都没发生」，读的人会以为链路断了或还没跑到。</p>
     *
     * <p><b>结论必须落库，不能只写日志</b>：日志会滚、按任务查不到；而「这次到底跑没跑验收、
     * 跑的是什么命令、退出码几」是事后判定「该返工还是该查环境」的唯一依据。</p>
     */
    private void recordAcceptance(Long taskId, Long subTaskId, AcceptanceVerifier.Result acceptance,
                                  String mergedSha) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", acceptance.status().name());
        payload.put("message", acceptance.message());
        payload.put("mergedSha", mergedSha == null ? "" : mergedSha);
        if (acceptance.verifiedSha() != null) {
            payload.put("verifiedSha", acceptance.verifiedSha());
        }
        if (acceptance.command() != null) {
            payload.put("cmd", acceptance.command());
        }
        if (acceptance.exitCode() != null) {
            payload.put("exitCode", acceptance.exitCode());
        }
        if (acceptance.output() != null) {
            payload.put("output", acceptance.output());
        }
        recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_ACCEPTANCE_VERIFIED, payload);
    }
}