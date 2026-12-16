package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.runtime.sandbox.SandboxRuntime;
import com.helloai.core.agent.runtime.sandbox.WorkspaceLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * 派发前的 git 前置（`GT-4` 的第一个小步 / `GT-2` 与 `GT-11` 的<b>唯一调用点</b>）。
 *
 * <h2>本类存在的理由：把三件已经写好的事串成一条，且只串一次</h2>
 * <ol>
 *   <li>仓库就位（{@link GitRepoProvisioner}，`GT-2`）；</li>
 *   <li>算序号 + 建执行者分支（{@link ExecutorBranchService}，`GT-11`）；</li>
 *   <li>把四项载荷交出去（{@link GitDispatchPayload}），由调用方写进 {@code sub_task.context}。</li>
 * </ol>
 *
 * <p>这三件事此前都「有类、没调用点」——`GT-2` / `GT-11` 的收口记录里都写过这条遗留。
 * 若由各派发入口各自拼一遍，必然出现「某个入口忘了建分支就直接派出去」：症状是外部 agent
 * 自己起一条分支、平台找不到产出，而<b>派发是成功的</b>，不报错。</p>
 *
 * <h2>为什么不在本类里写 {@code sub_task.context}</h2>
 * <p>{@code sub_task.context} 属 {@code task} 域，本类在 {@code agent} 域；跨域直写是「直捅」
 * （CODE_STYLE §7.1）。同一理由已在 {@code SubTaskDispatchServiceImpl#recordDispatchSnapshot}
 * 的注释里写过一次——那里把快照的写入留在 task 域、把选人留在 agent 域。本类沿用同一条切分：
 * <b>算在 agent 域，写回在 task 域</b>。</p>
 *
 * <h2>四条「不猜」（末条是配置禁忌，不是猜）</h2>
 * <ul>
 *   <li><b>不是 git 任务就不猜</b>：未声明 {@code context.repoUrl} ⇒ {@link Status#NOT_GIT_TASK}，
 *       不建目录、不建分支、不写载荷（零副作用）。</li>
 *   <li><b>起点不猜</b>：这是该子任务第一次执行（本地 &amp; 远端都没有 {@code a{n}}）时基线必然是
 *       仓库 HEAD，无需决策；一旦已有分支，{@code continue} 还是 {@code fresh} 必须由调用方声明，
 *       拿不到就 {@link Status#START_POINT_UNDECIDED}。<b>给默认值不会报错</b>，只会造出一批
 *       「看起来在返工、其实在错误基线上接着改」的任务。</li>
 *   <li><b>失败不当没事</b>：仓库拉不下来 / 序号算不出 / 建分支失败一律向外报，不降级为
 *       「先派出去再说」——派出去以后 agent 仍会照常干活，只是产出无处可寻。</li>
 *   <li><b>★环境不匹配不硬派</b>：沙箱没有把仓库挂进容器时（{@code volume-enabled=false} /
 *       已开卷但未配任何卷源 / {@code reuse-enabled=false} 走一次性不挂卷 / {@code scope=subtask}
 *       把工作区与仓库拆到不同目录）⇒ {@link Status#ENV_UNSUPPORTED}。判据两条，见
 *       {@link #checkSandboxCompatibility}：<b>盘得挂进去</b>，且<b>挂的必须是同一个目录</b>。</li>
 * </ul>
 *
 * <h2>派发重试不许烧序号</h2>
 * <p>派发可能重试（选人后 agent 掉线、进程重启、人工重派）。若每次都新建分支，序号会一路烧到
 * {@link ExecutorBranchService#MAX_CREATE_ROUNDS} 之外，最后表现为「连续被抢先，放弃建分支」，
 * 而真实原因只是「派发重试了几次」。故本类先看<b>上一轮已经算好的那条分支是否还没被写过</b>
 * （tip 与载荷里的 {@code baseSha} 相同 ⇒ 一个 commit 都没进去）⇒ 直接复用，序号不动。</p>
 */
@Component
public class GitDispatchPreparer {

    private static final Logger log = LoggerFactory.getLogger(GitDispatchPreparer.class);

    private final GitRepoProvisioner repoProvisioner;
    private final ExecutorBranchService branchService;
    private final OpenSandboxProperties sandboxProperties;

    /**
     * 远端通道——<b>本类不需要它，且刻意保留这个依赖</b>（`GT-7`，2026-11-27）。
     *
     * <h3>★为什么留着一个没有读取方的字段</h3>
     * <p>本类跑在 {@code confirmPlan} 的同步 HTTP 路径上，<b>一次网络动作都不该发起</b>；
     * 远端任务分支由 {@code GitRemoteBranchPrepareTask} 异步建（见 {@code checkRemoteTaskBranch}）。
     * 那么这里为什么还要持有网关？</p>
     *
     * <p>因为「同步路径零网络 IO」这条判据<b>必须可被观测</b>，而它唯一的观测通道是
     * 「把网关传进来、再断言它一次都没被调用」（{@code GitDispatchPreparerTest#shouldNotTouchRemoteDuringSyncDispatch}）。
     * 而「观测不到」这件事在本类上已经被验证过两次：</p>
     * <ol>
     *   <li>只看「远端有没有 {@code helloai/} 分支」——内联的 {@code createRemoteBranch} 若因基线
     *       在本地不可达而静默失败，远端同样不会有分支，<b>缺陷藏得过去</b>；</li>
     *   <li>看远端 bare 仓的 ref 快照 + {@code FETCH_HEAD} 存在性——{@code FETCH_HEAD} 写在
     *       <b>发起 fetch 的那一侧</b>，bare 远端被 fetch 时 ref 不变，<b>注入 {@code fetchInto}
     *       后测试依然全绿</b>。</li>
     * </ol>
     * <p>两版的共同病根是都在观测「远端的副作用」，而「发了请求但没留下痕迹」完全合法。
     * 把依赖留在构造函数里，测试就能用 spy 直接量「网关被调用了几次」，这是网络动作本身。</p>
     *
     * <p><b>所以：删掉这个字段会让那条断言退化成同义反复</b>（不传进来当然不会被调用），
     * 那才是真正测不到东西。<b>不要因为 IDE 报「未使用」就把它清掉</b>；同理，
     * 也不要「顺手」在这里补一个 {@code fetch}——那正是本字段存在所要防的事。</p>
     */
    @SuppressWarnings("unused")
    private final GitRemoteGateway remoteGateway;
    private final GitCredentialBindingService gitCredentialBindingService;

    public GitDispatchPreparer(GitRepoProvisioner repoProvisioner, ExecutorBranchService branchService,
                               OpenSandboxProperties sandboxProperties, GitRemoteGateway remoteGateway) {
        this(repoProvisioner, branchService, sandboxProperties, remoteGateway, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitDispatchPreparer(GitRepoProvisioner repoProvisioner, ExecutorBranchService branchService,
                               OpenSandboxProperties sandboxProperties, GitRemoteGateway remoteGateway,
                               GitCredentialBindingService gitCredentialBindingService) {
        this.repoProvisioner = repoProvisioner;
        this.branchService = branchService;
        this.sandboxProperties = sandboxProperties;
        this.remoteGateway = remoteGateway;
        this.gitCredentialBindingService = gitCredentialBindingService;
    }

    /** 前置结论（每一种都对应调用方的不同动作，不合并）。 */
    public enum Status {
        /** 未声明仓库地址：这条链路对本任务不适用，<b>零副作用</b>。 */
        NOT_GIT_TASK,
        /** 分支已就位、载荷可用 ⇒ 可以派发。 */
        PREPARED,
        /** 该子任务已有执行者分支，但没有声明本次起点（`continue` / `fresh`）。 */
        START_POINT_UNDECIDED,
        /** 声明不合规（地址不在白名单）。 */
        REJECTED,
        /**
         * 环境不支持：沙箱配置把工作区与仓库拆到了不同目录，仓库根本挂不进沙箱。
         *
         * <p><b>为什么不并进 {@link #REJECTED}</b>：两者的处置动作完全不同——{@code REJECTED} 要去
         * 改任务声明（或加白名单），本项要去改<b>部署配置</b>。合成一个，人会去翻白名单，
         * 而那里没有任何问题。</p>
         */
        ENV_UNSUPPORTED,
        /**
         * 远端任务分支连试多次仍未建成（`GT-7`）：<b>配置类不可自愈</b>。
         *
         * <p>判据是 {@link GitRemoteBranchIntent#exhausted}（连续失败达阈值），此时
         * 远端不可达 / 凭证无效 / 基线 sha 不存在这类原因重派一万次结果恒定。必须落
         * {@code BLOCKED}（precheck）等人工，否则孤儿巡检每轮撞同一条错，且外部 agent
         * 会按载荷自建一条落在别的起点的分支——派发与执行都会「成功」，缺陷只体现在分叉上。</p>
         *
         * <p><b>与「尚未就绪」的区别</b>：未达阈值只缓一轮（{@code PREPARED} +
         * {@code remoteBranchReady=false}），不到阈值不能判死；已耗尽才进本状态。
         * 两者处置相反，不能合成一个状态。</p>
         *
         * <p><b>只对远端分支必需方成立</b>：是否要求远端分支由调用方通过
         * {@code remoteBranchRequired} 声明。内部 LLM 在沙箱里不跑 git，产出由平台代
         * commit 到执行者分支，不必因远端建分支失败被一并挡住。</p>
         */
        REMOTE_BRANCH_UNAVAILABLE,
        /**
         * 远端任务分支尚未建成、但未达失败阈值（`GT-9` 真机发现）：
         * <b>本轮不创建执行者分支</b>，子任务保持 PENDING 等下一轮。
         *
         * <p>若沿用「PREPARED + remoteBranchReady=false」，载荷会被调用方丢弃，但 a1 分支
         * 已经建出来了；下一轮重派时 {@code previousPayload=null} 且已有 a1，序号变 a2，
         * 平台要求声明起点 ⇒ {@code START_POINT_UNDECIDED}，外部链从此卡死。</p>
         */
        REMOTE_BRANCH_NOT_READY,
        /** 真试了但失败（能力未启用 / 仓库拉不下来 / 序号算不出 / 建分支失败）。 */
        FAILED
    }

    /**
     * 前置结论。
     *
     * @param status       结论
     * @param payload      载荷（仅 {@link Status#PREPARED} 非空）
     * @param attempt      执行者分支序号（仅 {@code PREPARED} 有意义）
     * @param reusedBranch 是否复用了上一轮算好的分支（true ⇒ 本次没有消耗新序号）
     * @param message      人可读原因（失败时是排障的唯一线索）
     * @param remoteBranchReady 远端任务分支是否已就绪（`GT-7`；<b>纯记账值判据，零网络 IO</b>）。
     *       为 false 时<b>仍可以是 PREPARED</b>——是否阻断由调用方按执行者类型决定：
     *       外部 agent 必须等它，内部 LLM 完全不需要它（沙箱里不跑 git）。
     */
    public record Result(Status status, GitDispatchPayload payload, int attempt,
                         boolean reusedBranch, String message, boolean remoteBranchReady) {

        /** 是否能继续派发。 */
        public boolean ok() {
            return status == Status.PREPARED;
        }

        static Result of(Status status, String message) {
            return new Result(status, null, 0, false, message, false);
        }
    }

    /**
     * 为一次派发准备好 git 语义。
     *
     * @param taskId          任务 ID
     * @param subTaskId       子任务 ID
     * @param taskContext     所在任务的 {@code context}（<b>仓库声明</b>来源；null / 空 ⇒ 非 git 任务）
     * @param subTaskContext  该子任务的 {@code context}（<b>本次起点声明</b>来源；null ⇒ 未声明）
     * @param previousPayload 该子任务<b>上一次派发</b>写下的载荷（用于复用判定；首次派发传 null）
     * @param explicitStart   调用方显式声明的起点，<b>优先于 {@code subTaskContext}</b>；
     *                        {@code null} 表示不覆盖，按 {@code subTaskContext} 读
     * @return 结论（不抛异常：失败也是结论，由调用方决定阻塞还是继续）
     */
    public Result prepare(Long taskId, Long subTaskId, Map<String, Object> taskContext,
                          Map<String, Object> subTaskContext,
                          GitDispatchPayload previousPayload, StartFrom explicitStart) {
        return prepare(taskId, subTaskId, taskContext, subTaskContext,
                previousPayload, explicitStart, false);
    }

    /**
     * 同 {@link #prepare(Long, Long, Map, Map, GitDispatchPayload, StartFrom)}，
     * 额外声明<b>本次派发是否必需远端任务分支</b>。
     *
     * <p>外部 agent 按载荷自行 clone，远端没有任务分支时只能自建（分叉），故必需；
     * 内部 LLM 在沙箱里不跑 git，不必需。只有必需方才会在失败计数耗尽时拿到
     * {@link Status#REMOTE_BRANCH_UNAVAILABLE}，非必需方仍按 {@code PREPARED} 放行
     * ——两件事的处置不同，不能由本类替调用方猜。</p>
     *
     * @param remoteBranchRequired 是否必需远端任务分支（见方法说明）
     * @return 结论（不抛异常：失败也是结论，由调用方决定阻塞还是继续）
     */
    public Result prepare(Long taskId, Long subTaskId, Map<String, Object> taskContext,
                          Map<String, Object> subTaskContext,
                          GitDispatchPayload previousPayload, StartFrom explicitStart,
                          boolean remoteBranchRequired) {
        if (taskId == null || subTaskId == null) {
            return Result.of(Status.FAILED, "缺少 taskId / subTaskId，无法定位任务仓库（taskId="
                    + taskId + ", subTaskId=" + subTaskId + "）");
        }
        RepoDeclaration decl = RepoDeclaration.fromContext(taskContext);
        if (!decl.hasRepoUrl()) {
            return Result.of(Status.NOT_GIT_TASK, "任务未声明 context.repoUrl，按非 git 任务派发");
        }
        // 非 git 任务必须在上面就返回：这两条配置禁忌只对「要往沙箱里挂仓库」的任务成立，
        // 拿它去拦一个纯写作任务是把开关管到不该管的地方。
        Optional<Result> envRejected = checkSandboxCompatibility(taskId, subTaskId);
        if (envRejected.isPresent()) {
            return envRejected.get();
        }
        // ★起点是**子任务级**语义，不能从 task.context 读（`GT-5`）：同一个任务下的 A/B 两个
        // 子任务可以一个 continue、一个 fresh（返工只针对其中一个）。声明落在
        // sub_task.context.startFrom，与 RepoDeclaration.KEY_START_FROM 同字面量。
        StartFrom declaredStart = explicitStart != null ? explicitStart : startFromOf(subTaskContext);

        GitRepoProvisioner.Result repo = repoProvisioner.ensureRepo(taskId, decl);
        if (!repo.ok()) {
            // REJECTED 与 FAILED 要分开：前者说明声明的地址本身不对（换地址或改白名单），
            // 后者说明试过但没成（网络 / 认证 / 基线不可解析）——两种排查起点完全不同
            Status status = repo.status() == GitRepoProvisioner.Status.REJECTED
                    ? Status.REJECTED : Status.FAILED;
            return Result.of(status, "任务仓库未就位（" + repo.status() + "）: " + repo.message());
        }
        Path repoDir = repo.repoDir();
        if (repoDir == null) {
            return Result.of(Status.FAILED, "任务仓库已就位但目录为空（内部不一致，疑似 workspace-root 配置漂移）");
        }

        // ★GT-7：远端任务分支的**就绪判据**（纯内存，零网络 IO —— 本方法跑在 confirmPlan 的
        //   同步路径上，见 checkRemoteTaskBranch 的注释）。真正建分支由 confirmPlan 落意图、
        //   由 GitRemoteBranchPrepareTask 异步完成；这里只回答「记账上就绪了吗」。
        //   未就绪**不阻断全部分支**：内部 LLM 在沙箱里不跑 git，它对远端分支完全不必需；
        //   阻断它会让「远端不可达」把内部任务一起挡住，那是两件无关的事。是否阻断由调用方
        //   按执行者类型决定（见 Result#remoteBranchReady 与 remoteBranchRequired）。
        RemoteBranchCheck remote = checkRemoteTaskBranch(taskContext);
        if (remoteBranchRequired && remote.exhausted()) {
            // 已耗尽（远端不可达 / 凭证无效 / 基线 sha 不存在）⇒ 重派一万次结果恒定。
            // 提前返回专有状态，由调用方落 BLOCKED（precheck），不再按「缓一轮」处理——
            // 否则外部 agent 会被反复派出去自建分叉，派发与执行都「成功」。
            return Result.of(Status.REMOTE_BRANCH_UNAVAILABLE, remote.message());
        }
        // 未就绪时不得先建执行者分支：分支一旦落盘，下一轮重派会被当成 a2 并要求声明起点。
        if (remoteBranchRequired && !remote.ready()) {
            return Result.of(Status.REMOTE_BRANCH_NOT_READY,
                    "远端任务分支尚未就绪，本轮不创建执行者分支，保持 PENDING 等异步建分支 job: "
                            + remote.message());
        }

        Optional<Result> reused = reuseIfUntouched(repoDir, decl, previousPayload, remote);
        if (reused.isPresent()) {
            return reused.get();
        }

        org.eclipse.jgit.transport.CredentialsProvider override = boundProvider(taskContext);
        int attempt;
        try {
            attempt = branchService.nextAttempt(repoDir, taskId, subTaskId, override);
        } catch (ExecutorBranchService.BranchSequenceUnavailableException e) {
            return Result.of(Status.FAILED, "执行者分支序号算不出来: " + e.getMessage());
        }

        StartFrom effective = declaredStart;
        String startPoint;
        if (attempt == 1) {
            // 第一次执行：还没有任何 a{n} ⇒ 基线必然是仓库当前 HEAD，不需要谁来决策
            if (declaredStart == StartFrom.CONTINUE) {
                log.debug("首次执行却声明了 continue（没有任何上一版可继承），按 fresh 处理: subTaskId={}", subTaskId);
            }
            effective = StartFrom.FRESH;
            startPoint = null;
        } else {
            if (effective == null) {
                return Result.of(Status.START_POINT_UNDECIDED,
                        "子任务已有执行者分支（下一次是 a" + attempt + "），但没有声明本次起点："
                                + "continue（从上一版 HEAD 接着做）/ fresh（从任务基线重来）。"
                                + "平台不猜——猜错不会报错，只会让返工在错误的基线上继续叠加。"
                                + "★声明位置：sub_task.context." + RepoDeclaration.KEY_START_FROM
                                + "（子任务级，不是 task.context——同一任务下不同子任务起点可以不同）");
            }
            try {
                startPoint = resolveStartPoint(repoDir, taskId, subTaskId, attempt, effective);
            } catch (ExecutorBranchService.BranchCreateException e) {
                return Result.of(Status.FAILED, "解析起点失败: " + e.getMessage());
            }
        }

        return createBranch(repoDir, taskId, subTaskId, decl, effective, startPoint, repo, remote,
                override, remoteBranchRequired);
    }

    // ------------------------------------------------------------------ 内部

    /**
     * `GT-7`：远端任务分支是否已就绪——<b>纯内存判据，零网络 IO</b>。
     *
     * <h3>★为什么这里只读、不建（2026-11-27 订正）</h3>
     * <p>本方法的前一版在这里<b>直接调 {@code createRemoteBranch}</b>（fetch + push）。
     * 那是错的：本类的调用点 {@code SubTaskDispatchServiceImpl#doDispatchPendingAuto} 跑在
     * {@code confirmPlan} 的<b>同步 HTTP 路径</b>上——用户点「确认草案」，请求线程里就执行了
     * 一次 clone/fetch/push 的网络往返。`GT-7` 对此有明文：「<b>不得内联进 {@code confirmPlan}</b>：
     * clone / push 是网络 IO，挂在同步 HTTP 请求路径上会让确认操作耗时不可控」。</p>
     *
     * <p>正解是 `GT-7` 的「{@code confirmPlan} 后异步建」：意图由 {@code confirmPlan} 落库，
     * 由 {@code GitRemoteBranchPrepareTask} 异步建并回写 {@link GitRemoteBranchIntent#KEY_READY}。
     * 本方法只回答「此刻**记账上**就绪了吗」。</p>
     *
     * <h3>为什么判据是「记账值」而不是 {@code ls-remote}</h3>
     * <p>后者同样是网络动作。用记账值意味着：<b>若 job 还没跑完，外部 agent 不会被放行</b>
     * ——它会停在 {@code PENDING} 等下一轮，而不是被派出去自建一条落在别的起点的分支。
     * 这正是 `GT-7` 验收判据「纯外部 agent 任务在<b>派发前</b>远端已存在任务分支」的落点。</p>
     *
     * @param taskContext 任务的 {@code context}（记账值来源）
     * @return 一行说明（供调用方拼日志 + 决定是否放行）
     */
    private RemoteBranchCheck checkRemoteTaskBranch(Map<String, Object> taskContext) {
        String readySha = GitRemoteBranchIntent.readySha(taskContext);
        if (readySha != null) {
            return new RemoteBranchCheck(true, "远端任务分支已就绪@" + readySha, false);
        }
        if (GitRemoteBranchIntent.exhausted(taskContext)) {
            // ★配置类不可自愈：重试一万次也还是同一个结果（远端不可达 / 凭证无效 /
            //   基线 sha 不存在）。必须在派发前置就拦住并给可读原因，否则外部 agent
            //   被派出去自建分叉——这正是 GT-7「建分支失败不得空等」要治的形态。
            return new RemoteBranchCheck(false,
                    "远端任务分支连试 " + GitRemoteBranchIntent.failures(taskContext)
                            + " 次仍未建成（远端不可达 / 凭证无效 / 基线 sha 不存在），"
                            + "外部执行不会成功——请查看时间线 " + TimelineEventCode.GIT_REMOTE_BRANCH_PREPARE_FAILED.code()
                            + " 的 reason 字段",
                    true);
        }
        return new RemoteBranchCheck(false,
                "远端任务分支尚未就绪（异步建分支 job 未完成或未排入），本轮不派发外部执行者", false);
    }

    /**
     * 远端任务分支就绪判据的结论。
     *
     * @param ready     是否已就绪（记账值存在）
     * @param message   人可读说明（进日志 / 阻塞原因）
     * @param exhausted 连续失败是否已达阈值（{@code false} ⇒ 只缓一轮，{@code true} ⇒ 等人工）
     */
    private record RemoteBranchCheck(boolean ready, String message, boolean exhausted) {
    }

    /**
     * 沙箱配置组合禁忌：成立时<b>仓库挂不进沙箱</b>，而派发与执行都会成功。
     *
     * <h3>为什么必须在派发前拦，而不是等审计发现</h3>
     * <p>三种组合的失败都是<b>静默</b>的，形状还不一样：</p>
     * <ul>
     *   <li><b>{@code volume-enabled=false}</b>（或开关开但 host/pvc/ossfs/workspace-root 全空）：
     *       {@code SandboxFactory#resolveVolumeSource} 直接返回 {@code null} ⇒ 不挂卷，
     *       {@code /workspace} 落在<b>容器可写层</b>。而 {@link GitRepoProvisioner#ensureRepo}
     *       照样把仓库 clone 到宿主盘并返回 {@code CLONED}——<b>两个都成功，中间断了一节</b>。
     *       执行器在容器内看不到 {@code /workspace/repo}，平台的审计去宿主盘读那份没人碰过的目录，
     *       结论是「无改动」。这是三者中最隐蔽的一条：{@code ensureRepo} 的返回值说成功。</li>
     *   <li><b>{@code reuse-enabled=false}</b>：句柄全走一次性（{@code oneshot-{sid}}），而一次性
     *       句柄<b>不挂卷</b>（`GT-2` 前置 A 已定：一次性没有稳定归属，挂宿主目录等于让所有一次性
     *       任务共用同一份）⇒ 沙箱内根本没有 {@code /workspace/repo}，执行器的写落在容器内层。</li>
     *   <li><b>{@code scope=subtask}</b>（回滚模式）：目录变成 {@code subtask-{sid}}，而仓库克隆在
     *       任务级目录（{@code workspace-{W}/repo}；存量任务为 {@code task-{T}/repo}，<b>仓库按任务
     *       克隆、跨子任务共享</b>）⇒ 执行器改的是 {@code subtask-*} 那份，平台审计读的是任务级
     *       那份，结论是<b>「无改动」</b>——看起来完全像 agent 没干活。</li>
     * </ul>
     * <p>共同点：派发成功、执行成功、审计说没改。<b>没有任何一处报错</b>，排查会先怀疑 agent。</p>
     *
     * <p>本方法与 {@code WorkspaceRef} 的解析口径<b>同源但不同层</b>：那边决定「这次用哪个目录」，
     * 这里回答「这次用哪个目录对不对」。判据只有两条，各自量一件事：</p>
     * <ol>
     *   <li><b>盘得挂进去</b>（{@code volume-enabled} 且至少配了一种卷源）——否则沙箱里没有那个目录；</li>
     *   <li><b>挂的必须是同一个目录</b>（{@code owner} 粒度与仓库一致）——否则改的和读的不是一份。</li>
     * </ol>
     * <p>第 1 条排在前面不是随意的：第 2 条讨论的是「挂哪份」，前提是「挂了」。把顺序倒过来，
     * 一个没挂卷的部署会先被告知「请把 scope 设回 task」，改完再跑第二次才被告知「请开启卷」。</p>
     */
    private Optional<Result> checkSandboxCompatibility(Long taskId, Long subTaskId) {
        if (sandboxProperties == null) {
            // 装配异常不在这里兜：真走到这里说明 Spring 侧缺 Bean，交给启动期暴露更好
            return Optional.empty();
        }
        if (!sandboxProperties.isVolumeEnabled()) {
            return Optional.of(Result.of(Status.ENV_UNSUPPORTED,
                    "沙箱未启用工作区卷（helloai.sandbox.opensandbox.volume-enabled=false）⇒ "
                            + "沙箱内不挂 /workspace，而仓库由平台 JGit 克隆在宿主任务级目录"
                            + "（workspace-{W}/repo，存量任务为 task-" + taskId + "/repo）"
                            + "、只经该卷可见 ⇒ 执行器看不到仓库，"
                            + "审计读的是没人碰过的那份（结论会是「无改动」而不报错）。"
                            + "本任务已声明仓库地址（context.repoUrl），不能在该配置下派发："
                            + "请开启 volume-enabled 并配好 workspace-root，或去掉仓库声明改走非 git 任务。"));
        }
        if (!hasVolumeSource()) {
            // volume-enabled=true 但四种卷源全空：resolveVolumeSource 依然返回 null（不挂卷）。
            // 与上一条分开报，是因为处置动作不同——上一条去翻开关，这一条去翻卷配置。
            return Optional.of(Result.of(Status.ENV_UNSUPPORTED,
                    "沙箱已启用工作区卷但未配置任何卷源"
                            + "（helloai.sandbox.opensandbox.volume.workspace-root / host-path / pvc / ossfs 全空）"
                            + "⇒ 实际仍不挂卷，仓库在宿主任务级目录（workspace-{W}/repo，"
                            + "存量任务为 task-" + taskId + "/repo）而沙箱内看不到。"
                            + "请至少配置 workspace-root（推荐，按任务隔离），或去掉仓库声明改走非 git 任务。"));
        }
        if (!sandboxProperties.isReuseEnabled()) {
            return Optional.of(Result.of(Status.ENV_UNSUPPORTED,
                    "沙箱复用已关闭（helloai.sandbox.opensandbox.reuse-enabled=false）⇒ 执行走一次性"
                            + "句柄且不挂卷，工作区在 oneshot-" + subTaskId + "、仓库在任务级目录"
                            + "（workspace-{W}/repo，存量任务为 task-" + taskId
                            + "/repo），沙箱内看不到 /workspace/repo。本任务已声明仓库地址"
                            + "（context.repoUrl），不能在该配置下派发：请开启复用，或去掉仓库声明"
                            + "改走非 git 任务。"));
        }
        String scope = sandboxProperties.getScope();
        if (scope != null && "subtask".equalsIgnoreCase(scope.trim())) {
            return Optional.of(Result.of(Status.ENV_UNSUPPORTED,
                    "沙箱作用域为 subtask 回滚模式（helloai.sandbox.opensandbox.scope=subtask）⇒ "
                            + "工作区在 subtask-" + subTaskId + "，而仓库按任务克隆在任务级目录"
                            + "（workspace-{W}/repo，存量任务为 task-" + taskId
                            + "/repo）⇒ 沙箱内看不到仓库，且审计读到的是执行器没碰过的目录"
                            + "（会报「无改动」而不报错）。git 任务要求任务级工作区：请把 scope 设回 task。"));
        }
        return Optional.empty();
    }

    /**
     * 从子任务 {@code context} 读起点声明。
     *
     * <p><b>为什么读不出就返回 {@code null} 而不是默认值</b>：起点策略选错不会报错，
     * 只会让返工在错误的基线上继续叠加（{@code continue} 选成 {@code fresh} 会丢掉上一版的改动，
     * 反之会在失败版本上接着改）。这类错误必须在派发期暴露，故未声明一律 {@code null}
     * ⇒ 调用方拿 {@link Status#START_POINT_UNDECIDED}。</p>
     *
     * <p><b>非法值同样返回 {@code null}</b>：拼错 {@code "Continue"} / {@code "reuse"} 时若静默
     * 落到某个默认档，等于替人做了一个他没做的决定。宁可报「未声明」。</p>
     */
    private static StartFrom startFromOf(Map<String, Object> subTaskContext) {
        if (subTaskContext == null || subTaskContext.isEmpty()) {
            return null;
        }
        Object raw = subTaskContext.get(RepoDeclaration.KEY_START_FROM);
        if (!(raw instanceof CharSequence chars)) {
            return null;
        }
        String text = chars.toString().trim();
        if (RepoDeclaration.START_FROM_CONTINUE.equals(text)) {
            return StartFrom.CONTINUE;
        }
        if (RepoDeclaration.START_FROM_FRESH.equals(text)) {
            return StartFrom.FRESH;
        }
        return null;
    }

    /**
     * 是否配了至少一种卷源（{@code workspace-root} / {@code host-path} / {@code pvc} / {@code ossfs}）。
     *
     * <p><b>为什么这四条要在本类重复一遍</b>：真正的判定在
     * {@code SandboxFactory#resolveVolumeSource}，但那是个包私有方法、且依赖 {@code WorkspaceRef}
     * 句柄；本类只需要回答「有没有可能挂上」。重复的代价是两处若分叉会出现「这里说能挂、
     * 那里算出 null」，故两边<b>字段集合与优先级必须一致</b>（见该方法的注释），改动时同批改。</p>
     *
     * <p>判空用 {@code workspace-root} 优先，与 {@code resolveVolumeSource} 的短路顺序同源。</p>
     */
    private boolean hasVolumeSource() {
        OpenSandboxProperties.Volume volume = sandboxProperties.getVolume();
        if (volume == null) {
            return false;
        }
        return hasText(volume.getWorkspaceRoot())
                || hasText(volume.getHostPath())
                || hasText(volume.getPvc())
                || hasText(volume.getOssfs());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 上一轮算好的分支是否<b>还没被写过</b>：是则原样复用，不新开序号。
     *
     * <p>判据只有一条——<b>tip 与载荷里的 {@code baseSha} 相同</b>。相同意味着「建完以后一个 commit
     * 都没进去」，那条分支就是为这次派发准备的、还没被任何人用过；不同则说明执行方已经开始写了，
     * 再派一次必须走「新建 + 起点决策」的正规路径。</p>
     *
     * <p>以下任一情形一律<b>不复用</b>（宁可多开一个序号，也不要把两条派发塞进同一条分支）：
     * 载荷为空 / 仓库地址变了 / 分支名不是合法的执行者分支名 / 分支已不存在。</p>
     */
    private Optional<Result> reuseIfUntouched(Path repoDir, RepoDeclaration decl,
                                              GitDispatchPayload prev, RemoteBranchCheck remote) {
        if (prev == null || prev.branchName() == null || prev.branchName().isBlank()) {
            return Optional.empty();
        }
        if (!decl.repoUrl().equals(prev.repoUrl())) {
            // 任务跑到一半换了仓库地址：旧分支属于旧仓库，绝不能复用（也不能拿它当基线）
            log.warn("任务仓库地址已变更，不复用旧执行者分支: old={}, new={}, branch={}",
                    prev.repoUrl(), decl.repoUrl(), prev.branchName());
            return Optional.empty();
        }
        Optional<BranchNaming.Parsed> parsed = BranchNaming.parse(prev.branchName());
        if (parsed.isEmpty() || !parsed.get().executor()) {
            log.warn("上一次载荷里的分支名不是合法的执行者分支名，忽略: branch={}", prev.branchName());
            return Optional.empty();
        }
        try {
            Optional<String> sha = branchService.refSha(repoDir, prev.branchName());
            if (sha.isPresent() && sha.get().equals(prev.baseSha())) {
                log.info("执行者分支尚未被写入，复用本次派发: branch={}, sha={}",
                        prev.branchName(), sha.get());
                return Optional.of(new Result(Status.PREPARED, prev,
                        parsed.get().attempt(), true, "复用未写入的执行者分支 " + prev.branchName(),
                        remote.ready()));
            }
            return Optional.empty();
        } catch (ExecutorBranchService.BranchCreateException e) {
            // 打不开仓库时 upstream 已经返回 FAILED 了，走不到这里；真走到这里按「不复用」处理，
            // 让后面的 nextAttempt 去报真正的原因（一次只报一个原因，不叠加）
            log.debug("复用判定读取 ref 失败，转为新建分支: branch={}, err={}",
                    prev.branchName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 起点 ref。
     *
     * <p>{@code continue} ⇒ 取 {@code a{attempt-1}}（max+1 的定义保证它一定存在）；
     * {@code fresh} ⇒ 取任务分支 {@code helloai/t{taskId}}，<b>建了才用</b>，没建就退回 {@code null}
     * （当前 HEAD = clone 时的任务基线）。</p>
     *
     * <p><b>{@code fresh} 的 {@code null} 退回是有前提的</b>：仓库 HEAD 必须仍然停在任务基线。
     * 平台代 commit（`GT-4` 主体）因此<b>不许 checkout 执行者分支</b>——一旦 HEAD 被移走，
     * 这里的 {@code null} 就会变成「从上一版拉出来」，而 {@code fresh} 的全部意义正是「不从上一版拉」。
     * 真需要移 HEAD 时，须同批改成读「任务基线 sha 的记账值」。</p>
     */
    private String resolveStartPoint(Path repoDir, long taskId, long subTaskId, int attempt,
                                     StartFrom effective) throws ExecutorBranchService.BranchCreateException {
        if (effective == StartFrom.CONTINUE) {
            return BranchNaming.executor(taskId, subTaskId, attempt - 1);
        }
        String taskBranch = BranchNaming.task(taskId);
        if (branchService.refSha(repoDir, taskBranch).isPresent()) {
            return taskBranch;
        }
        log.info("任务分支尚无本地副本，fresh 起点退回仓库 HEAD（= 任务基线）: taskBranch={}", taskBranch);
        return null;
    }

    /** `G-060`：任务来源会话绑定的凭据（未绑定 / 非 git / 测试构造 ⇒ null，回落全局）。 */
    private org.eclipse.jgit.transport.CredentialsProvider boundProvider(
            java.util.Map<String, Object> taskContext) {
        if (gitCredentialBindingService == null || taskContext == null) {
            return null;
        }
        try {
            String repoUrl = RepoDeclaration.fromContext(taskContext).repoUrl();
            Object rawConversationId = taskContext.get("conversationId");
            if (repoUrl == null || rawConversationId == null) {
                return null;
            }
            Long conversationId = rawConversationId instanceof Number number
                    ? number.longValue() : Long.valueOf(String.valueOf(rawConversationId).trim());
            GitCredentialBindingService.Bound bound =
                    gitCredentialBindingService.resolve(conversationId, null, repoUrl);
            if (bound == null) {
                return null;
            }
            String username = bound.username() == null || bound.username().isBlank()
                    ? "oauth2" : bound.username().trim();
            return new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                    username, bound.token());
        } catch (Exception e) {
            log.warn("解析会话级 Git 凭证失败（执行者分支序号按全局处理）: err={}", e.getMessage());
            return null;
        }
    }

    private Result createBranch(Path repoDir, long taskId, long subTaskId, RepoDeclaration decl,
                                StartFrom effective, String startPoint, GitRepoProvisioner.Result repo,
                                RemoteBranchCheck remote,
                                org.eclipse.jgit.transport.CredentialsProvider override,
                                boolean remoteBranchRequired) {
        ExecutorBranchService.Created created;
        try {
            created = branchService.create(repoDir, taskId, subTaskId, startPoint, override);
        } catch (ExecutorBranchService.BranchSequenceUnavailableException
                 | ExecutorBranchService.BranchCreateException e) {
            return Result.of(Status.FAILED, "建执行者分支失败: " + e.getMessage());
        }
        // ★分支建好之后才 clone 执行方工作区（`GT-8` 丙形态）：反过来的话 clone 出来的仓库里
        //   没有刚建的 a{n}，代提交会命中「执行者分支不存在」——而它明明刚建过。
        String workDir = prepareExecutorWorkspace(taskId, subTaskId, created.name());
        if (workDir == null) {
            // 隔离形态拿不到 ⇒ 不派发。回落到平台仓会让「变更互覆」变成偶发缺陷（见方法注释）
            return Result.of(Status.FAILED, "执行方独立工作区准备失败（见上方 git 日志的 clone 原因）:"
                    + " taskId=" + taskId + ", subTaskId=" + subTaskId + ", branch=" + created.name());
        }
        GitDispatchPayload payload = new GitDispatchPayload(
                decl.repoUrl(), created.startSha(), created.name(),
                GitDispatchPayload.codeOf(effective),
                // 外部执行者在自己的 clone 提交，workDir 是内部 LLM 沙箱目录；
                // 外部载荷不写该字段，候选集成才会按远端取回其提交。
                remoteBranchRequired ? null : workDir);
        log.info("git 派发前置完成: taskId={}, subTaskId={}, branch={}, attempt={}, baseSha={}, startFrom={}, repo={}, workDir={}, remote={}",
                taskId, subTaskId, created.name(), created.attempt(), created.startSha(),
                payload.startFrom(), repo.status(), workDir, remote.message());
        return new Result(Status.PREPARED, payload, created.attempt(), false,
                "已建执行者分支 " + created.name(), remote.ready());
    }

    /**
     * 准备执行方独立 clone，并返回它在<b>容器内</b>的绝对路径（`GT-8` 丙形态）。
     *
     * <h3>★为什么失败要整条派发失败，而不是回落平台仓</h3>
     * <p>回落等于「隔离时灵时不灵」：一部分子任务在共享仓里写，一部分在自己的 clone 里写，
     * 而<b>两种都会成功</b>——「变更互覆」这个缺陷就变成偶发、无法复现。宁可派不出去
     * （带可读原因），也不要在不确定的隔离形态上跑。</p>
     *
     * <h3>为什么返回容器内路径而不是宿主路径</h3>
     * <p>载荷的消费方是执行方（在容器里读写文件），宿主路径对它没有意义。宿主路径由
     * {@code WorkspaceLayout.execRepoDir} 现算——两处各存一份必然分叉（判据 4）。</p>
     *
     * @param branch 已建好的执行者分支名
     * @return 容器内绝对路径；失败 ⇒ {@code null}（由调用方据此拒绝派发）
     */
    private String prepareExecutorWorkspace(Long taskId, Long subTaskId, String branch) {
        GitRepoProvisioner.Result exec = repoProvisioner.ensureExecutorClone(taskId, subTaskId, branch);
        return exec.ok()
                ? SandboxRuntime.WORKSPACE_DIR + "/" + WorkspaceLayout.EXEC_LEAF + "/"
                        + WorkspaceLayout.EXEC_LEAF_ITEM_PREFIX + subTaskId + "/" + WorkspaceLayout.REPO_LEAF
                : null;
    }
}
