package com.helloai.core.agent.runtime.git;

import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.tool.ToolInvocationContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/**
 * 执行器的 git 审计工具（`GT-3`）：{@code internal_git_status} / {@code internal_git_diff}。
 *
 * <h2>为什么单独成类，不并入 {@code InternalLlmExecutorTools}</h2>
 * <p>后者已 1322 行（CODE_STYLE §9：{@code >1000} 行必须做拆分评估）。继续往里堆，会让
 * 「内部工具通道」变成一个谁也读不完的上帝类；而这些工具与其余内部工具<b>依赖完全不同</b>
 * ——它们要 JGit、要工作区根配置，而其余工具要的是业务服务。落在 {@code runtime.git} 还有一条
 * 硬理由：架构守卫组 5 规定 {@code org.eclipse.jgit} 只许出现在本包，jgit 依赖因此不外溢。</p>
 *
 * <h2>为什么工具在本平台「可能永远不可用」</h2>
 * <p>它要求两件事同时成立：{@code helloai.git.enabled=true} 且配了
 * {@code volume.workspace-root}（仓库需要一个宿主目录落盘）。任一不成立即从模型可见列表摘除
 * （见 {@code GitAuditToolContributor}）——<b>不是</b>返回「不可用」让模型反复试。
 * 理由与沙箱工具一致：暴露一个必然失败的工具，模型无从判断「没启用」还是「坏了」。</p>
 *
 * <h2>为什么不在这里 clone</h2>
 * <p>clone 是写动作（落盘 + 写 {@code .git/config}），审计是读动作。把写混进读工具，会让
 * 「只想看一眼改了什么」变成副作用调用。故本类<b>只读</b>，仓库未就位时如实报「未就位」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitAuditTools {

    /** 工具名（与 {@code @Tool(name=…)} 逐字一致，供可用性声明与单测引用）。 */
    public static final String TOOL_GIT_STATUS = "internal_git_status";

    /** 工具名（同上）。 */
    public static final String TOOL_GIT_DIFF = "internal_git_diff";

    private final GitWorkspaceLocator workspaceLocator;

    /**
     * `GT-6`：审计基线记账值的读取通道（{@code task.context.gitAuditBase}）。
     *
     * <p><b>为什么是端口而不是 {@code TaskService}</b>：{@code agent(4)} 低于 {@code task(2)}，
     * 直接依赖构成 CODE_STYLE §6 反向依赖（架构守卫组 1 会红）。端口归消费方
     * {@code agent.port}、实现归提供方 task 侧，{@code task → agent} 顺向合法。</p>
     */
    private final GitTaskContextPort gitTaskContextPort;

    /**
     * `GT-6`③：子任务状态读取通道（判断「这份 diff 能不能当完整快照用」）。
     *
     * <p>复用既有 {@link SubTaskQueryPort} 的 {@code findById}——<b>不新增能力位</b>。
     * 教训（判据 39 第二形态）：为了「看起来对称」新建一个只读状态的窄端口，结果只有一个
     * 调用方且与既有端口语义完全重合，属重复抽象。这里需要的正是「按 ID 取快照」，
     * 既有方法已经覆盖。</p>
     */
    private final SubTaskQueryPort subTaskQueryPort;

    /**
     * 查看工作区相对某个基线的改动清单（`GT-3`，对应 {@code git status} 的语义）。
     *
     * @param agentId 执行者 Agent ID（平台自动注入，无需填写）
     * @param taskId  任务 ID（平台自动注入；用于定位工作区目录）
     * @param base    基础引用（分支名 / sha；留空 ⇒ {@code HEAD}）
     * @return 改动清单文本；仓库未就位时返回可读的失败说明
     */
    @Tool(name = TOOL_GIT_STATUS, description = """
            【何时使用】需要确认「我（或上一个执行者）到底改了哪些文件」时调用。比在沙箱里跑命令更可靠：
            返回的是平台侧直接读工作区目录得到的结论，不含 shell 依赖。
            【Gotchas】
            - 基线默认是 HEAD（= 最近一次提交）。要看「相对任务基线改了什么」请显式传 base（分支名或 sha）
            - **已应用 .gitignore**：被忽略的构建产物（node_modules 等）不会出现在清单里，
              与平台代提交的口径一致（审计列出的改动 == 提交会包含的改动）
            - 本工具读的是宿主工作区，不读写 .git/index ⇒ 与沙箱里正在写文件的执行器**不冲突**
            - 仓库还没 clone 时返回「未就位」而不是报错，此时应先确认任务是否声明了仓库
            【相关工具】internal_git_diff（看具体改动内容）
            """)
    public Object internalGitStatus(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "任务 ID（平台自动注入，无需填写）", required = false) Long taskId,
            @ToolParam(description = "基础引用：分支名或 commit sha（留空=HEAD）", required = false) String base) {
        ToolInvocationContext.Ids ids = ToolInvocationContext.current();
        if (ids == null) {
            return "拒绝：缺少执行链上下文（本工具只能由内部执行链调用）。";
        }
        // 一律用绑定的 taskId，不采信入参：入口的 taskId 形参只是注入落点（schema 门控），
        // 若拿模型给的值去定位工作区，等于允许它读任意任务的仓库。
        Path repoDir = resolveAuditRepoDir(ids);
        if (repoDir == null) {
            return repoDirUnavailable(ids.taskId());
        }
        // `GT-6`③：审计只在子任务终态后才算数（见 statusGateReason 的注释）
        String gateReason = statusGateReason(ids.subTaskId());
        try {
            GitAuditReader.AuditReport report =
                    GitAuditReader.audit(repoDir, resolveBase(ids.taskId(), base), false);
            return gateReason == null ? formatStatus(report) : formatStatus(report) + gateReason;
        } catch (GitAuditReader.NotARepositoryException e) {
            return "仓库未就位：" + e.getMessage();
        }
    }

    /**
     * 查看具体改动内容（`GT-3`，对应 {@code git diff} 的语义）。
     *
     * <p>两种用法互斥：</p>
     * <ul>
     *   <li>给 {@code base} ⇒ 工作区相对该基线的 unified diff；</li>
     *   <li>给 {@code trailerSubTaskId} ⇒ 按 {@code SubTask-Id} trailer 聚合提交清单
     *       （跨分支看「同一子任务的多次尝试都提交了什么」）。</li>
     * </ul>
     *
     * @param agentId          执行者 Agent ID（平台自动注入）
     * @param taskId           任务 ID（平台自动注入）
     * @param base             基础引用（留空 ⇒ {@code HEAD}）
     * @param pathOnly         只列文件名、不返回 patch（大改动时先看清单）
     * @param trailerSubTaskId 按该子任务 trailer 聚合提交（与 base 互斥，给了它就不算工作区 diff）
     * @return diff 文本或提交清单文本
     */
    @Tool(name = TOOL_GIT_DIFF, description = """
            【何时使用】需要看「具体改了什么内容」而不是只列文件名时调用；或需要把同一子任务的多次尝试
            （a1 / a2 …）并起来看时，用 trailerSubTaskId 走聚合。
            【Gotchas】
            - 两种模式**互斥**：传 base ⇒ 工作区相对该基线的 diff；传 trailerSubTaskId ⇒ 列出该子任务的提交
            - 浅克隆（cloneDepth=1）时历史只有最近一次提交，聚合结果偏少是**预期**，不代表只做过一次
            - patch 单条上限约 16000 字符、文件最多 200 个；超限会明说「已截断」，不会静默少给
            - 大改动先用 pathOnly=true 看清单，再对具体文件看内容
            【相关工具】internal_git_status（先看有哪些文件变了）
            """)
    public Object internalGitDiff(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "任务 ID（平台自动注入，无需填写）", required = false) Long taskId,
            @ToolParam(description = "基础引用：分支名或 commit sha（留空=HEAD）", required = false) String base,
            @ToolParam(description = "只列文件名、不返回 patch（大改动时先看清单）", required = false) Boolean pathOnly,
            @ToolParam(description = "按该子任务 trailer 聚合提交（与 base 互斥）", required = false) String trailerSubTaskId) {
        ToolInvocationContext.Ids ids = ToolInvocationContext.current();
        if (ids == null) {
            return "拒绝：缺少执行链上下文（本工具只能由内部执行链调用）。";
        }
        Path repoDir = resolveAuditRepoDir(ids);
        if (repoDir == null) {
            return repoDirUnavailable(ids.taskId());
        }
        boolean listOnly = Boolean.TRUE.equals(pathOnly);
        // `GT-6`③：审计只在子任务终态后才算数（见 statusGateReason 的注释）
        String gateReason = statusGateReason(ids.subTaskId());
        try {
            if (trailerSubTaskId != null && !trailerSubTaskId.isBlank()) {
                List<GitAuditReader.CommitInfo> commits = GitAuditReader.commitsByTrailer(
                        repoDir, GitTrailers.SUB_TASK, trailerSubTaskId, GitAuditReader.MAX_COMMITS);
                // 按 trailer 聚合的是「已发生的提交」，提交本身即终态锚点 ⇒ 不加状态门
                return formatCommits(commits, trailerSubTaskId);
            }
            GitAuditReader.AuditReport report =
                    GitAuditReader.audit(repoDir, resolveBase(ids.taskId(), base), !listOnly);
            String text = formatDiff(report, listOnly);
            return gateReason == null ? text : text + gateReason;
        } catch (GitAuditReader.NotARepositoryException e) {
            return "仓库未就位：" + e.getMessage();
        }
    }

    /**
     * `GT-6`③：审计时机必须绑定「子任务已终态」——<b>本方法只产出提示语，不拦截审计</b>。
     *
     * <h3>为什么必须绑终态</h3>
     * <p>`GT-0` ② 实测：容器每 8ms 向 3.6KB 文件追加一行，宿主 JGit 连读三次分别看到
     * 81 / 187 / 200 行，<b>每次末行都完整</b>（无截断半行）、且读不到 EOF。⇒ 「diff 看起来
     * 完整 / 文件末尾正常」<b>不能</b>用来推断「执行方写完了」：写中途拿到的是一份
     * <b>看起来完全合法、只是偏短</b>的快照。基于它的任何结论（尤其「这条验收点没做」）
     * 可能是在评审一个尚未完成的中间状态。</p>
     *
     * <h3>为什么是「只加提示、不拒绝」而不是 fail-close</h3>
     * <p>执行中途调用审计是<b>合法且必要</b>的（模型自查「我改到哪了」）。真正要防的不是
     * 「调了审计」，而是「把中途快照当终态结论」——计划原文的口径是
     * 「执行中途调用审计<b>不产出「缺交付」类结论</b>（只产出「尚未完成」）」，
     * 所以处置必须落在<b>结论的语气</b>上，而不是让工具不可用。若在此处直接拒绝，
     * 模型会失去唯一的自查手段，反而更容易在没看 diff 的情况下瞎报完成。</p>
     *
     * <h3>为什么把「平台事实」写进返回文本而不是只写日志</h3>
     * <p>工具返回文本是模型<b>唯一</b>能看到的通道（judge 39 第一形态的反面：能力位做了、
     * 没有读取方等于没做）。日志里的人读得到、模型读不到，等于这条判据不存在。</p>
     *
     * @param subTaskId 子任务 ID（执行链绑定；为 null 时无法判定，按「无提示」处理）
     * @return 需追加到工具输出末尾的提示段；无需提示时返回 {@code null}
     */
    String statusGateReason(Long subTaskId) {
        if (subTaskId == null) {
            // 判不了就不说：编一条「可能未完成」的提示反而会误导（同 resolveBase 不编 sha）
            return null;
        }
        SubTaskSnapshot snapshot;
        try {
            snapshot = subTaskQueryPort.findById(subTaskId);
        } catch (Exception e) {
            // 读不到状态不算错误：审计本身仍可用，只是少了这条限定
            log.debug("读取子任务状态失败，跳过终态提示: subTaskId={}, err={}", subTaskId, e.toString());
            return null;
        }
        if (snapshot == null || snapshot.status() == null) {
            return null;
        }
        if (auditSettled(snapshot.status())) {
            return null;
        }
        return "\n\n【★审计时机提示（平台事实，不是本次改动的问题）】\n"
                + "当前子任务状态为 " + snapshot.status() + "，**尚未进入结算态**。\n"
                + "执行中途工作区仍在被写入：实测同一文件连读三次会得到 81 / 187 / 200 行三种结果，"
                + "**每次末行都完整、读不到 EOF**——也就是说这份 diff 可能是一份「看起来合法、只是偏短」的中间快照。\n"
                + "因此本次结论只能用于「我改到哪了」这类自查，**不得作为「某条验收点没做 / 交付缺失」的依据**；"
                + "需要判定缺失，请等子任务提交后再审计。";
    }

    /**
     * 审计是否可以「当作完整快照」使用——<b>判据是「工作区还会不会被继续写」，不是状态机意义上的终态</b>。
     *
     * <h3>★为什么不叫 {@code isTerminal}（两件不同的事，别合并）</h3>
     * <p>状态机里只有 {@code DONE} / {@code CANCELLED} 是终态（{@code TRANSITIONS.put(..., Set.of())}）；
     * {@code DEAD_LETTER} <b>有</b>出边（可人工重派回 {@code ASSIGNED} / {@code DONE} / {@code REWORK}），
     * 枚举注释也明写「非终态」。但审计要的不是「再也不会变」，而是
     * <b>「此刻没有人在往这个工作区里写」</b>——死信是熔断后的停放态，执行已经停了，
     * 快照因此是稳定的。反过来，若把死信判成「还要等」，任何进入死信的子任务都永远拿不到
     * 一份可当结论用的 diff，而这恰恰是人工介入时最需要看的东西。</p>
     *
     * <p>故本方法<b>刻意不叫</b> {@code isTerminal}：名字叫终态就会有人按状态机口径去「修正」它，
     * 把 {@code DEAD_LETTER} 移出去，然后在人工介入场景上踩空。</p>
     *
     * @param status 子任务当前状态
     * @return true = 工作区已结算（不会再被写入），审计结果可当完整快照使用
     */
    private static boolean auditSettled(SubTaskStatus status) {
        return status == SubTaskStatus.DONE
                || status == SubTaskStatus.CANCELLED
                // 死信：熔断停放、执行已停，工作区不会被继续写（但可被重派 ⇒ 不是状态机终态）
                || status == SubTaskStatus.DEAD_LETTER;
    }

    /**
     * 审计读哪个仓库：载荷带 {@code workDir} 时读执行方独立 clone，否则读平台仓。
     *
     * <p><b>为什么不能只读平台仓</b>（`GT-8` 丙形态）：内部 LLM 在 {@code exec/s{sid}/repo}
     * 里写文件，平台仓是干净的。只读平台仓会得到「工作区与基线一致」，而执行者明明写了文件——
     * 与代提交那条「在平台仓算得到空提交」是同一个错误的两面。判据与
     * {@code ExecutorCommitCoordinator} / {@code GitBoundarySyncService} 同源：看载荷的
     * {@code workDir}，而不是猜目录是否存在。</p>
     */
    Path resolveAuditRepoDir(ToolInvocationContext.Ids ids) {
        if (ids == null || ids.taskId() == null) {
            return null;
        }
        if (ids.subTaskId() != null) {
            try {
                SubTaskSnapshot subTask = subTaskQueryPort.findById(ids.subTaskId());
                if (subTask != null) {
                    GitDispatchPayload payload = GitDispatchPayload.from(
                            subTask.context() == null ? null : subTask.context().get(GitDispatchPayload.KEY));
                    if (payload != null && payload.workDir() != null) {
                        Path exec = workspaceLocator.execRepoDir(ids.taskId(), ids.subTaskId());
                        if (exec != null) {
                            return exec;
                        }
                    }
                }
            } catch (Exception e) {
                // 读不到载荷按平台仓处理：审计精度下降，但不该让工具整个不可用
                log.debug("读取子任务 gitDispatch 失败，回落平台仓: subTaskId={}, err={}",
                        ids.subTaskId(), e.toString());
            }
        }
        return workspaceLocator.repoDir(ids.taskId());
    }

    /**
     * 任务工作区的仓库目录解析——委托 {@link GitWorkspaceLocator}（与约束文档的
     * {@code repoPath} 通道共用同一份解析，不在此处重算）。
     */
    Path resolveRepoDir(Long taskId) {
        return workspaceLocator.repoDir(taskId);
    }

    /**
     * 解析本次审计实际使用的基线（`GT-6`）。
     *
     * <h3>★为什么默认基线不能直接留空（= {@code HEAD}）</h3>
     * <p>审计读的是「工作区相对基线改了什么」，而工作区的 {@code HEAD} 是<b>任务分支 tip</b>
     * ——它会在一个子任务审完、另一个子任务合进来之后<b>前移</b>。那时再拿 {@code HEAD} 当基线，
     * 算出来是「相对本子任务自己的提交改了什么」，差异恒为空：reviewer 看到「一行没改」，
     * 然后判「这条验收点没做」。<b>不报错，看起来完全像 agent 没干活</b>。</p>
     *
     * <p>正确基线是 k=reviewer 审的那一刻看到的那份</p>：由 `GT-12A` 的工作区前进在
     * 前进成功后写入 {@code task.context.gitAuditBase}（冻结值），这里优先取它。</p>
     *
     * <h3>三档优先级，以及为什么第 3 档仍可能不准</h3>
     * <ol>
     *   <li><b>模型显式传 base</b> —— 它自己指定要比的对象，原样使用（不自作聪明地覆盖）；
     *       传了非法值由 {@code GitAuditReader} 报「base 无法解析」，不静默回落；</li>
     *   <li><b>记账值 {@code gitAuditBase}</b> —— reviewer 看到的那份，权威；</li>
     *   <li><b>任务分支 tip</b> —— 兜底。★这一档在并发合并下会多算别人的改动（把已合入的
     *       其他子任务提交算成本子任务的），故只是兜底而非常态；</li>
     * </ol>
     * <p>三档都取不到（无 taskId / 无工作区）⇒ 返回 {@code null}，让 {@code audit} 走它自己的
     * 「base 无法解析」报错——<b>不编一个 sha 出来</b>。</p>
     *
     * @param taskId 任务 ID（执行链注入）
     * @param base   模型显式传入的基线（可为空）
     * @return 实际使用的基线引用；全不可得 ⇒ {@code null}
     */
    String resolveBase(Long taskId, String base) {
        if (base != null && !base.isBlank()) {
            return base.trim();
        }
        if (taskId == null) {
            return null;
        }
        String recorded = null;
        try {
            // 用端口读单个键，不读整段 context：审计只需 gitAuditBase，
            // 整段读会让「顺手读别的键」变成隐式耦合（见 GitTaskContextPort 注释）
            recorded = gitTaskContextPort.findContextText(taskId, GitBoundarySyncService.KEY_AUDIT_BASE);
        } catch (Exception e) {
            // 读不到记账值不算错误：回落到分支 tip 只是精度下降，不该让工具直接不可用
            log.debug("读取审计基线记账值失败，回落到任务分支 tip: taskId={}, err={}", taskId, e.toString());
        }
        if (recorded == null && taskId != null) {
            recorded = localTaskBranchTip(taskId);
        }
        return recorded;
    }

    /**
     * 第 3 档兜底：直接取任务分支 tip。
     *
     * <p>不去问 {@code GitBoundarySyncService}:它需要 JGit + 工作区定位，而本类只需要
     * 「一个能当 base 的引用名」。分支名本身就可以当 base 用（{@code audit} 会自己 resolve），
     * 且这个引用由 {@link BranchNaming} 唯一生成——不在这里拼字符串。</p>
     */
    private String localTaskBranchTip(Long taskId) {
        if (workspaceLocator.repoDir(taskId) == null) {
            return null;
        }
        return BranchNaming.task(taskId);
    }

    /**
     * 「定位不到仓库」的可分辨说明。
     *
     * <p>两种原因必须分开说：执行链没绑定 taskId ⇒ 是<b>平台注入链</b>的问题（工具被人在没有任务
     * 上下文的路径上调用）；配了 taskId 但没有工作区根 ⇒ 是<b>部署配置</b>的问题。
     * 合成一句「仓库未就位」时，两种情况会引向完全不同的排查动作。</p>
     */
    private String repoDirUnavailable(Long taskId) {
        if (taskId == null) {
            return "仓库未就位：执行链未绑定任务 ID（无法确定读哪个任务的工作区）。";
        }
        String root = workspaceLocator.workspaceRoot();
        if (root == null || root.isBlank()) {
            return "仓库未就位：未配置工作区根（volume.workspace-root），无法定位任务 "
                    + taskId + " 的工作区。";
        }
        return "仓库未就位：git 能力未启用（helloai.git.enabled=false），任务 " + taskId
                + " 的仓库不会被克隆，故无内容可读。";
    }

    /** status 文本：头行回显基线，正文一行一个文件。 */
    private static String formatStatus(GitAuditReader.AuditReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("【git status】base=").append(report.baseRef())
                .append('(').append(shortSha(report.baseSha())).append(") → 工作区");
        appendHead(sb, report);
        sb.append("改动 ").append(report.changes().size()).append(" 个文件");
        if (report.truncated()) {
            sb.append("（共 ").append(report.totalChanges()).append("，已截断）");
        }
        sb.append("：\n");
        for (GitAuditReader.FileChange change : report.changes()) {
            sb.append("  ").append(marker(change.changeType())).append(' ')
                    .append(change.path()).append('\n');
        }
        if (report.changes().isEmpty()) {
            sb.append("  （工作区与基线一致，无改动）\n");
        }
        sb.append("说明：已应用 .gitignore（与代提交同一棵树）；本工具不读写 .git/index。\n");
        return sb.toString();
    }

    /** diff 文本：头行 + 逐文件 patch（{@code listOnly} 时只有清单）。 */
    private static String formatDiff(GitAuditReader.AuditReport report, boolean listOnly) {
        StringBuilder sb = new StringBuilder();
        sb.append("【git diff】base=").append(report.baseRef())
                .append('(').append(shortSha(report.baseSha())).append(") → 工作区");
        appendHead(sb, report);
        sb.append("文件 ").append(report.changes().size()).append(" 个");
        if (report.truncated()) {
            sb.append("（共 ").append(report.totalChanges()).append("，已截断）");
        }
        sb.append(listOnly ? "（仅清单）：\n" : "：\n");
        int index = 1;
        for (GitAuditReader.FileChange change : report.changes()) {
            sb.append("--- ").append(index++).append('/').append(report.changes().size())
                    .append(' ').append(marker(change.changeType())).append(' ')
                    .append(change.path()).append('\n');
            if (change.patch() != null && !change.patch().isBlank()) {
                sb.append(change.patch());
                if (!change.patch().endsWith("\n")) {
                    sb.append('\n');
                }
            }
        }
        if (report.changes().isEmpty()) {
            sb.append("  （工作区与基线一致，无改动）\n");
        }
        return sb.toString();
    }

    /** 提交清单文本（trailer 聚合）。 */
    private static String formatCommits(List<GitAuditReader.CommitInfo> commits, String subTaskId) {
        StringBuilder sb = new StringBuilder();
        sb.append("【按 SubTask-Id=").append(subTaskId).append(" 聚合提交】命中 ")
                .append(commits.size()).append(" 条：\n");
        for (GitAuditReader.CommitInfo commit : commits) {
            sb.append("  ").append(commit.shortSha()).append(' ').append(commit.subject());
            if (commit.agentId() != null) {
                sb.append("  [Agent-Id=").append(commit.agentId()).append(']');
            }
            sb.append('\n');
        }
        if (commits.isEmpty()) {
            sb.append("  （无命中：该子任务尚无带此 trailer 的提交，或历史已被浅克隆截断）\n");
        }
        sb.append("说明：浅克隆（cloneDepth=1）下历史只有最近一次提交，条目偏少属预期。\n");
        return sb.toString();
    }

    private static void appendHead(StringBuilder sb, GitAuditReader.AuditReport report) {
        sb.append(", head=").append(shortSha(report.headSha()));
        if (report.branch() != null) {
            sb.append(", 分支=").append(report.branch());
        }
        sb.append('\n');
    }

    /** 改动类型单字符标记（对齐 {@code git status --short} 的读法）。 */
    private static String marker(String changeType) {
        return switch (changeType) {
            case "ADD" -> "A";
            case "DELETE" -> "D";
            case "RENAME" -> "R";
            case "COPY" -> "C";
            default -> "M";
        };
    }

    private static String shortSha(String sha) {
        if (sha == null || sha.isBlank()) {
            return "无";
        }
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }
}
