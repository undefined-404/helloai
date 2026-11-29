package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 代提交的<b>唯一调用入口</b>（`GT-4`）：回答「这次执行要不要提交、提交到哪、成没成」。
 *
 * <h2>为什么不直接让调用方去调 {@link ExecutorCommitService}</h2>
 * <p>{@code ExecutorCommitService} 要的参数全是<b>平台内部结构</b>（仓库目录、执行者分支全名、
 * 子任务 ID、执行者 ID），而调用点（执行链）手里只有「子任务快照 + 执行结果」。让调用点自己
 * 从 {@code sub_task.context.gitDispatch} 里读载荷、自己拼仓库路径，等于把「git 任务的判据」
 * 散到执行链里——那是**第二个**判「是不是 git 任务」的地方，两个判断迟早不一致，而不一致的症状是
 * 「有一个入口不提交」（派发侧的教训同源：{@code GitDispatchPreparer} 之所以只留一个调用点，就是
 * 怕漏一个入口）。</p>
 *
 * <h2>为什么返回结论而不是抛异常</h2>
 * <p>本类在主链上、在<b>执行已经成功之后</b>。此刻抛异常会把「已经跑完的执行」判成失败，
 * 或者让结果回写被跳过——那等于「一次提交失败把产出弄丢了」。故所有可预期失败都收成
 * {@link Status#FAILED} + 原因，由调用方落时间线；<b>失败必须留痕</b>，不能静默当成「没改动」。</p>
 *
 * <h2>为什么失败时<b>不</b>提交（调用方按执行状态调用，本类不判）</h2>
 * <p>{@code GT-0} ② 实测：执行器正在写文件时读到的是<b>看起来完全合法、只是偏短</b>的快照，
 * 末行完整、读不到 EOF。把这种快照提成一个 commit，下一次 {@code continue} 就会以它作基线——
 * 在半成品上叠加，而且每一步都「成功」。失败现场不会因此丢失：仓库目录保留，审计工具直接读
 * 工作区（base 取载荷里的 {@code baseSha}）即可算出改动。<b>提交只用来钉住「一个可用的基线」，
 * 不用来保存现场。</b></p>
 *
 * <h2>提交说明从哪来</h2>
 * <p>平台在这里<b>代写</b>说明：{@code subject} 用子任务标题（{@code git log} 里一眼看出做了什么），
 * 正文用执行产出的前 {@value #BODY_EXCERPT_CHARS} 字。执行器不提供说明不是缺陷——内部 LLM 在沙箱里
 * 不跑 git，它没有地方写 commit message；真正的改动清单由 {@link GitAuditReader} 从树里算，
 * 不依赖这段文字。</p>
 */
@Component
public class ExecutorCommitCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ExecutorCommitCoordinator.class);

    /** commit 标题上限（沿用 git 社区惯例，超长在 {@code git log --oneline} 里会被截）。 */
    private static final int SUBJECT_MAX_CHARS = 72;

    /** commit 正文取产出的前若干字：说明位，不是完整报告（完整报告在产出正文里）。 */
    private static final int BODY_EXCERPT_CHARS = 400;

    private final ExecutorCommitService commitService;
    private final GitWorkspaceLocator workspaceLocator;

    public ExecutorCommitCoordinator(ExecutorCommitService commitService,
                                     GitWorkspaceLocator workspaceLocator) {
        this.commitService = commitService;
        this.workspaceLocator = workspaceLocator;
    }

    /** 一次代提交的结论（每一种对应调用方的不同留痕动作）。 */
    public enum Status {
        /** 该子任务没有 git 派发载荷 ⇒ 非 git 任务，什么都不做。 */
        NOT_APPLICABLE,
        /** 产生了新提交。 */
        COMMITTED,
        /** 工作区与父提交的树相同 ⇒ 没改动，不建空提交。 */
        UNCHANGED,
        /** 该提交但失败了（原因在 {@code message}，调用方必须留痕）。 */
        FAILED
    }

    /**
     * 结论。
     *
     * @param status  结论
     * @param branch  执行者分支（{@link Status#NOT_APPLICABLE} 时为 {@code null}）
     * @param sha     提交后的分支 tip（{@code UNCHANGED} / {@code COMMITTED} 时有值）
     * @param message 人可读说明（失败时是唯一线索）
     */
    public record Outcome(Status status, String branch, String sha, String message) {

        public boolean committed() {
            return status == Status.COMMITTED;
        }

        /** 是否需要留痕（非 git 任务不必往时间线里塞一条「什么也没发生」）。 */
        public boolean noteworthy() {
            return status != Status.NOT_APPLICABLE;
        }

        static Outcome of(Status status, String message) {
            return new Outcome(status, null, null, message);
        }
    }

    /**
     * 若该子任务声明过仓库，则把工作区快照提交到它的执行者分支。
     *
     * @param taskId       任务 ID（仓库目录按任务定位）
     * @param subTaskId    子任务 ID
     * @param agentId      执行者 ID（写 {@code Agent-Id} trailer）
     * @param subTaskContext 子任务 {@code context}（载荷来源；null ⇒ 非 git 任务）
     * @param subTaskTitle 子任务标题（commit 标题；空白时兜底）
     * @param executionOutput 执行产出（commit 正文摘要；可为 null）
     * @return 结论（<b>不抛异常</b>）
     */
    public Outcome commitIfDeclared(Long taskId, Long subTaskId, Long agentId,
                                    Map<String, Object> subTaskContext, String subTaskTitle,
                                    String executionOutput) {
        GitDispatchPayload payload = payloadOf(subTaskContext);
        if (payload == null) {
            return Outcome.of(Status.NOT_APPLICABLE, "未声明 git 派发载荷，按非 git 任务处理");
        }
        return doCommit(taskId, subTaskId, agentId, payload,
                subjectOf(subTaskTitle, subTaskId), excerptOf(executionOutput));
    }

    /**
     * `GT-4②`：执行中途按阶段提交（subject 由执行者模型给出）。
     *
     * <p>与 {@link #commitIfDeclared} 共用同一提交路径（载荷 / 目录 / 边界 / 写者切分 / 幂等），
     * 差异只有提交说明来源；最终提交仍由执行结束时的 {@code commitIfDeclared} 负责，
     * 阶段提交之后若已无新改动会得到 {@code UNCHANGED}，不会建空提交。</p>
     */
    public Outcome commitStaged(Long taskId, Long subTaskId, Long agentId,
                                Map<String, Object> subTaskContext, String subject, String body) {
        GitDispatchPayload payload = payloadOf(subTaskContext);
        if (payload == null) {
            return Outcome.of(Status.NOT_APPLICABLE, "未声明 git 派发载荷，按非 git 任务处理");
        }
        return doCommit(taskId, subTaskId, agentId, payload, subject, body);
    }

    private Outcome doCommit(Long taskId, Long subTaskId, Long agentId, GitDispatchPayload payload,
                             String subject, String body) {
        // 载荷残缺不能猜着补：缺 baseSha 就不知道父提交，缺 branchName 就不知道写哪
        List<String> missing = payload.missingFields();
        if (!missing.isEmpty()) {
            return Outcome.of(Status.FAILED, "git 派发载荷残缺（缺 " + String.join(" / ", missing)
                    + "），拒绝猜测后提交: subTaskId=" + subTaskId);
        }
        if (taskId == null || subTaskId == null || agentId == null) {
            return Outcome.of(Status.FAILED, "缺少 taskId / subTaskId / agentId，无法定位仓库与执行者"
                    + "（taskId=" + taskId + ", subTaskId=" + subTaskId + ", agentId=" + agentId + "）");
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            // 两个原因（git 未启用 / 未配工作区根）在这一层无法区分，交给 message 说清两处该看哪
            return Outcome.of(Status.FAILED, "仓库目录无法定位：请检查 helloai.git.enabled 与"
                    + " helloai.sandbox.opensandbox.volume.workspace-root: taskId=" + taskId);
        }
        // ★GT-8 丙形态：载荷带 workDir ⇒ 工作区在执行方独立 clone 里，提交必须**在那里**算。
        //   在平台仓算会得到「工作区与父提交相同」的空提交——因为平台仓里根本没有 agent 写的文件，
        //   而 UNCHANGED 会被读成「这次执行没改动」，与事实相反且不报错。
        Path commitRepo = repoDir;
        if (payload.workDir() != null) {
            Path exec = workspaceLocator.execRepoDir(taskId, subTaskId);
            if (exec == null) {
                return Outcome.of(Status.FAILED, "载荷声明了执行方工作目录但定位不到对应目录"
                        + "（exec/s" + subTaskId + "）: taskId=" + taskId);
            }
            // ★★★建提交之前必须确认浅克隆边界在位（2026-11-29 真机，两次踩到）
            //
            //   为什么放在这里、而不是只放在 GitRepoProvisioner 里：
            //   {@code ensureExecutorClone} 只在**派发链**（SubTaskDispatchServiceImpl#prepareGitDispatch）
            //   被调用；而人工驳回重跑（ReviewServiceImpl#createReview → reworkFresh →
            //   createAssignedCommand）**直接建执行命令、绕过派发链** ⇒ 那条路径上
            //   provisioner 一次都不会执行。可 payload（含 workDir）是从上一轮 context 里带过来的，
            //   代提交照样会跑 —— 于是「边界继承」这件事在重跑路径上无人负责。
            //   代提交是唯一真正需要边界的动作（建提交要沿 parent 链判快进），
            //   就应当在它之前把前置条件核实到，而不是依赖某个可能不被走到的上游。
            //
            //   症状与修复前完全一样：MissingObjectException: Missing commit <边界提交的父>。
            //   上游修了却不生效时，看日志会误判成「修复没编译进去」，排查成本极高。
            //
            //   ★★传 exec 而不是 commitRepo：本方法执行到这里时 commitRepo 还没被赋值
            //   （`commitRepo = exec` 在下面），传它进去等于把两个相同路径当「共享形态」跳过。
            //   这个顺序错误真机上表现为「诊断显示 workDir 读到了、边界检查却报共享形态」——
            //   看起来像载荷解析失败，实际是赋值顺序。先把 exec 赋给 commitRepo 再调用。
            commitRepo = exec;
            try {
                ensureShallowBoundary(repoDir, commitRepo);
            } catch (IOException e) {
                return Outcome.of(Status.FAILED, "建提交前补浅克隆边界失败（否则 RefUpdate 判快进会 "
                        + "MissingObject）: " + e.getMessage());
            }
        }
        try {
            ExecutorCommitService.CommitResult result = commitService.commit(
                    commitRepo, payload.branchName(), subTaskId, agentId, subject, body);
            if (result.created()) {
                return new Outcome(Status.COMMITTED, payload.branchName(), result.sha(),
                        "已提交到 " + payload.branchName());
            }
            // ★丙形态的「写错目录」守卫（2026-11-29 真机发现）：UNCHANGED 在共享形态下是正常
            //   结论（只读子任务确实没改动），但在丙形态下多出一种截然不同的成因——执行方把文件
            //   写进了平台仓 `/workspace/repo` 而不是自己的 clone。此时两边都不报错，UNCHANGED
            //   被读成「这次执行没改动」，与事实正相反，且下一环节会当成「代码没问题」放行。
            //   判据：exec 仓无改动 **且** 平台仓有改动 ⇒ 几乎必然是写错目录。宁可判失败并说清
            //   该写哪，也不要让它静默通过（判据 32：断言要落在会因该条件而改变的那个分支上）。
            if (payload.workDir() != null && hasUncommittedChanges(repoDir)) {
                return Outcome.of(Status.FAILED, "执行方未在声明的工作目录里产生改动: 期望 "
                        + payload.workDir() + "（exec 仓干净），但平台仓 " + repoDir
                        + " 有未提交改动 —— 执行方很可能把文件写进了 /workspace/repo 而不是 "
                        + payload.workDir() + "。请按派发时声明的「工作目录」重做本步。");
            }
            return new Outcome(Status.UNCHANGED, payload.branchName(), result.sha(),
                    "工作区与父提交相同，未产生提交（不建空提交，否则复用判据会白烧一个序号）");
        } catch (ExecutorCommitService.CommitException e) {
            return Outcome.of(Status.FAILED, "代提交失败: " + e.getMessage());
        }
    }

    /**
     * 该仓库是否有未提交改动（含未跟踪文件）。
     *
     * <p>只用于上方的「写错目录」判据，不参与提交决策：异常一律回 {@code false}，
     * 让主路径回落到原本的 UNCHANGED 语义——守卫本身不制造新的失败模式。</p>
     */
    private static boolean hasUncommittedChanges(Path repoDir) {
        if (repoDir == null) {
            return false;
        }
        try (Git git = Git.open(repoDir.toFile())) {
            return !git.status().call().isClean();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 确保 {@code commitRepo} 带着与平台仓一致的浅克隆边界（建提交前的必要条件）。
     *
     * <p><b>为什么代提交要自己管这件事</b>：平台仓是 {@code cloneDepth=1} 浅克隆，
     * 而 JGit 从浅克隆源再 clone 时<b>不会</b>把 {@code .git/shallow} 带过去 —— 新仓
     * {@code rev-parse --is-shallow-repository} 返回 false（自称完整），但边界提交的父对象
     * 根本不存在。这种「自称完整、实际残缺」的仓库，{@code writeTree} /
     * {@code CommitBuilder.insert} / {@code parseCommit(tip)} <b>全部成功</b>，只在
     * {@code RefUpdate.update()} 里 {@code RevWalk.isMergedInto} 沿 parent 链走时抛
     * {@code MissingObjectException: Missing commit <父sha>} —— 失败点在最末端，
     * 报出的原因与真实成因（边界丢失）差得很远。</p>
     *
     * <p><b>为什么不只依赖 {@link GitRepoProvisioner}</b>：那条路径只在派发链上执行；
     * 人工驳回重跑直接建执行命令、绕过派发链，payload 却从上一轮 context 带过来，
     * 代提交照样会跑。所以「边界在位」必须由真正需要它的这一步自己核实。</p>
     *
     * <p>修法取「如实承认自己是浅克隆」而不是 {@code forceUpdate=true}：后者也能过，
     * 但它是让 JGit <b>跳过</b>这次检查，等于把「父链不完整」继续藏起来，
     * 下一个遍历历史的环节（合并、审计、merge-base）会以别的方式再炸一次。</p>
     */
    private static void ensureShallowBoundary(Path platformRepo, Path commitRepo) throws IOException {
        if (commitRepo == null || commitRepo.equals(platformRepo)) {
            // 共享形态：平台仓本身就是浅克隆源，边界天然在（它就是那个 .git/shallow 的持有者）
            return;
        }
        GitRepoProvisioner.inheritShallowBoundary(platformRepo, commitRepo);
    }

    /** 读载荷；没有 / 结构不符 ⇒ {@code null}（= 非 git 任务）。 */
    private static GitDispatchPayload payloadOf(Map<String, Object> subTaskContext) {
        if (subTaskContext == null || subTaskContext.isEmpty()) {
            return null;
        }
        return GitDispatchPayload.from(subTaskContext.get(GitDispatchPayload.KEY));
    }

    /**
     * commit 标题：子任务标题优先。
     *
     * <p>标题为空时兜底成「子任务 s{id} 执行产出」——这里兜底是安全的（只是给 {@code git log}
     * 补一个人可读的标签），与「起点不猜」「载荷缺项不猜」不是一类：那些选错会改变代码基线，
     * 这个选错只影响一句说明。</p>
     */
    private static String subjectOf(String title, Long subTaskId) {
        String text = title == null ? "" : title.strip().replace('\n', ' ');
        if (text.isEmpty()) {
            text = "子任务 s" + subTaskId + " 执行产出";
        }
        return text.length() <= SUBJECT_MAX_CHARS
                ? text : text.substring(0, SUBJECT_MAX_CHARS) + "…";
    }

    /** 正文摘要：产出前若干字 + 截断标注（不静默截断）。 */
    private static String excerptOf(String output) {
        if (output == null || output.isBlank()) {
            return null;
        }
        String text = output.strip();
        if (text.length() <= BODY_EXCERPT_CHARS) {
            return text;
        }
        return text.substring(0, BODY_EXCERPT_CHARS) + "\n…(执行产出共 " + text.length() + " 字符，此处为摘要)";
    }
}
