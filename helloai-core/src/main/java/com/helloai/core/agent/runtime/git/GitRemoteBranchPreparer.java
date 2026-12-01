package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 「`confirmPlan` 后异步建远端任务分支」的<b>唯一执行点</b>（`GT-7`）。
 *
 * <h2>为什么必须是异步（这是 `GT-7` 明文订正的那一条）</h2>
 * <p>原表述「lazy ensure，首次需要工作区时建」在<b>纯外部 agent 任务上永不触发</b>——
 * 外部 agent 不从平台工作区取代码，只按派发载荷里的 {@code repoUrl} / {@code branchName}
 * 自行 clone；远端没有那条分支时它<b>只能自建</b>，于是分叉，而派发与执行都会「成功」。
 * 正解是 {@code confirmPlan} 落「待建分支」意图，由本类异步建。</p>
 *
 * <p><b>反向的错法更隐蔽</b>：把建分支<b>内联进 {@code confirmPlan}</b>（或内联进它的同步派发链）
 * 也能让远端有分支，于是「分支存在」这个验收判据会通过——但确认操作从此要等一次
 * clone + fetch + push 的网络往返，`GT-7` 明确禁止，`ADR-008` §18.2 / §13.5④ 也否掉了
 * 「git IO 混入单事务」。故同步侧只允许读记账值。</p>
 *
 * <h2>三条状态迁移（写回 {@code task.context}，由本类经 task 域服务完成）</h2>
 * <ol>
 *   <li><b>成功</b> ⇒ 写 {@link GitRemoteBranchIntent#KEY_READY}=sha、清意图、清失败计数；</li>
 *   <li><b>瞬时失败</b> ⇒ 失败计数 +1、<b>保留意图</b>（下一轮再试）；</li>
 *   <li><b>配置类失败</b>（远端不可达 / 凭证无效 / 基线不存在）⇒ 同样计数，但达到
 *       {@link GitRemoteBranchIntent#CONFIG_FAILURE_THRESHOLD} 后意图<b>保留</b>而派发前置转阻塞
 *       ——`GT-7`「建分支失败不得空等」的落点。</li>
 * </ol>
 *
 * <p><b>为什么不在这里把子任务置 BLOCKED</b>：本类只负责「分支这件事的状态」，脏活（改子任务状态）
 * 属 {@code task} 域且需要「按执行者类型区分」（内部 LLM 不需要远端分支）。让 job 去改子任务，
 * 就会出现「job 阻塞了一条内部任务」的形态——而它根本不需要这条分支。
 * 判据留给派发前置（{@code GitDispatchPreparer#checkRemoteTaskBranch} + 调用方按类型决定）。</p>
 *
 * <h2>幂等</h2>
 * <p>同一任务被扫到多次是常态（job 每轮重扫）。{@link GitRemoteGateway#createRemoteBranch}
 * 对「远端已存在且同 sha」返回 {@code ALREADY_EXISTS} 并算成功，故重复执行不会重复推送、
 * 也不会重复记事件以外的东西。</p>
 */
@Component
public class GitRemoteBranchPreparer {

    private static final Logger log = LoggerFactory.getLogger(GitRemoteBranchPreparer.class);

    /** 单轮处理上限（防单轮阻塞调度）。 */
    public static final int DEFAULT_BATCH_LIMIT = 20;

    private final GitProperties gitProperties;
    private final GitTaskContextPort gitTaskContextPort;
    private final GitBoundarySyncService boundarySyncService;
    private final TaskTimelinePort taskTimelinePort;
    private final GitCredentialBindingService gitCredentialBindingService;

    /** 测试 / 无绑定场景的兼容构造（不解析会话级凭证）。 */
    public GitRemoteBranchPreparer(GitProperties gitProperties,
                                   GitTaskContextPort gitTaskContextPort,
                                   GitBoundarySyncService boundarySyncService,
                                   TaskTimelinePort taskTimelinePort) {
        this(gitProperties, gitTaskContextPort, boundarySyncService, taskTimelinePort, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitRemoteBranchPreparer(GitProperties gitProperties,
                                   GitTaskContextPort gitTaskContextPort,
                                   GitBoundarySyncService boundarySyncService,
                                   TaskTimelinePort taskTimelinePort,
                                   GitCredentialBindingService gitCredentialBindingService) {
        this.gitProperties = gitProperties;
        this.gitTaskContextPort = gitTaskContextPort;
        this.boundarySyncService = boundarySyncService;
        this.taskTimelinePort = taskTimelinePort;
        this.gitCredentialBindingService = gitCredentialBindingService;
    }

    /** 单轮统计。 */
    public record Report(int scanned, int prepared, int failed) {

        public boolean isEmpty() {
            return scanned == 0;
        }
    }

    /**
     * 处理一批待建分支意图。
     *
     * @return 单轮统计（不抛异常：单条失败只记日志，不阻塞同轮其它任务）
     */
    public Report prepareOnce(int limit) {
        if (!gitProperties.isEnabled()) {
            return new Report(0, 0, 0);
        }
        List<Long> taskIds = gitTaskContextPort.listTasksPendingRemoteBranch(limit);
        if (taskIds == null || taskIds.isEmpty()) {
            return new Report(0, 0, 0);
        }
        int prepared = 0;
        int failed = 0;
        for (Long taskId : taskIds) {
            try {
                if (prepareOne(taskId)) {
                    prepared++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                // 单条异常不影响同轮其它任务（与 ReviewerRecheckTask 同口径）
                log.error("远端任务分支建立异常: taskId={}", taskId, e);
            }
        }
        return new Report(taskIds.size(), prepared, failed);
    }

    /**
     * 处理单个任务的待建意图。
     *
     * @return 是否成功建成（含「远端本来就有且同 sha」的幂等命中）
     */
    public boolean prepareOne(Long taskId) {
        if (taskId == null) {
            return false;
        }
        // 一次取快照，三键（意图 / 就绪 / 失败计数）在这个快照上判断——
        // 分三次读会在两次读之间被别的实例改成中间态
        Map<String, Object> context = gitTaskContextPort.findContext(taskId);
        if (context == null) {
            return false;
        }
        if (!GitRemoteBranchIntent.isPending(context)) {
            // 意图已被别的实例消费（ShedLock 之外的并发窗口），或本来就不是 git 任务
            return true;
        }
        // ★基线来源：任务声明优先。没声明时 ensureRemoteTaskBranch 会取仓库 HEAD —— 但那条路
        //   只在「平台已有工作区」时成立；声明也没写、仓库也没就位时它返回 FAILED，
        //   失败原因会进时间线（这正是要的：不静默）。
        String baseSha = RepoDeclaration.fromContext(context).baseSha();
        GitRemoteGateway.CreateBranchResult result =
                boundarySyncService.ensureRemoteTaskBranch(taskId, baseSha,
                        boundProvider(context, taskId));
        Map<String, Object> patch = new HashMap<>();
        // ★「成功」必须同时有 sha：KEY_READY 的值就是派发前置的解密后判据，写进空值等于
        //   把「已就绪」记成 null——下一轮仍判未就绪，但本轮会误清意图（不再重扫），
        //   任务从此静默卡死。缺 sha 一律走失败路径，让计数继续累加、意图保留。
        String sha = result.sha();
        if (result.ok() && sha != null && !sha.isBlank()) {
            patch.put(GitRemoteBranchIntent.KEY_READY, sha);
            // ★清意图必须显式置 null：留着一个时间戳会让 job 每轮重扫同一任务，
            //   而 createRemoteBranch 的幂等命中会把它记成「本轮又建成了」——
            //   统计数字越来越好看，实际什么也没做（这类自我美化最难发现）。
            patch.put(GitRemoteBranchIntent.KEY_INTENT, null);
            patch.put(GitRemoteBranchIntent.KEY_FAILURES, 0);
            applyPatch(taskId, patch);
            recordEvent(taskId, TimelineEventCode.GIT_REMOTE_BRANCH_PREPARED, Map.of(
                    "branch", BranchNaming.task(taskId),
                    "sha", sha,
                    "status", result.status().name()));
            log.info("远端任务分支已建立: taskId={}, status={}, sha={}",
                    taskId, result.status(), sha);
            return true;
        }

        String reason = result.ok()
                ? "远端返回成功但未给出分支 sha（记账无法成立，按失败重试）"
                : reasonOf(result);
        // 归因：认证 / 仓库不存在 / host 不匹配这类不会自愈，一次即达阈值（别再白等 90s）；
        // 网络类仍按 3 次阈值，给远端抖动留自愈窗口（与 Argo 只对瞬态错误重试同口径）。
        GitTransportErrors.Kind kind = result.ok() ? null : result.kind();
        boolean nonSelfHealing = kind != null && kind.nonSelfHealing();
        int failures = nonSelfHealing
                ? Math.max(GitRemoteBranchIntent.failures(context) + 1,
                        GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD)
                : GitRemoteBranchIntent.failures(context) + 1;
        patch.put(GitRemoteBranchIntent.KEY_FAILURES, failures);
        if (kind != null) {
            patch.put(GitRemoteBranchIntent.KEY_LAST_ERROR, Map.of(
                    "kind", kind.name(),
                    "message", reason,
                    "at", OffsetDateTime.now().toString()));
        }
        // 意图**保留**：瞬时失败要靠下一轮重试自愈；配置类失败也保留，让计数继续累加，
        // 派发前置据 exhausted() 转阻塞（而不是在这里把任务判死）
        applyPatch(taskId, patch);
        String blockedAction = failures >= GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD
                ? (nonSelfHealing
                        ? actionOf(kind)
                        : "连续失败已达阈值：外部执行者派发将被阻塞；请核对远端可达性、凭证明文与基线 sha")
                : "等下一轮重试（尚未达阈值）";
        recordEvent(taskId, TimelineEventCode.GIT_REMOTE_BRANCH_PREPARE_FAILED, Map.of(
                "branch", BranchNaming.task(taskId),
                "status", result.status().name(),
                "reason", reason,
                "errorKind", kind == null ? "" : kind.name(),
                "failures", failures,
                "action", blockedAction));
        // ★占位符顺序必须与参数顺序逐字对应：此前写成「（第 {} 次）: taskId={}」而参数是
        //   (taskId, failures, ...)，于是日志把 taskId 印进「第 N 次」、把失败计数印进
        //   「taskId=」，读者看到「第 2126884607122427905 次」还以为是计数器溢出了。
        //   这类错位不影响逻辑，但会让「重试了几次 / 是不是同一个任务」这两个排障基本问题
        //   全部答错，且两处都是数字，肉眼极难发现。
        log.warn("远端任务分支建立失败（第 {} 次）: taskId={}, status={}, reason={}",
                failures, taskId, result.status(), reason);
        return false;
    }

    /**
     * 失败原因的人话版本。
     *
     * <p><b>为什么单独抽一层</b>：{@code CreateBranchStatus.FAILED} 把「远端不可达」「凭证无效」
     * 「基线不存在」三类打包在一起，而三类的处置动作完全不同（查网络 / 查凭证明文 / 改基线声明）。
     * 原始 {@code message} 已经区分了它们，这里只是把它抬到时间线的 {@code reason} 字段，
     * 让处置人不必点开日志。</p>
     */
    /** `G-060`：任务来源会话绑定了该仓库的凭据时，用绑定的 token 建分支（否则回落全局）。 */
    private org.eclipse.jgit.transport.CredentialsProvider boundProvider(
            java.util.Map<String, Object> context, Long taskId) {
        if (gitCredentialBindingService == null) {
            return null;
        }
        try {
            String repoUrl = RepoDeclaration.fromContext(context).repoUrl();
            Object rawConversationId = context.get("conversationId");
            if (repoUrl == null || rawConversationId == null) {
                return null;
            }
            Long conversationId = rawConversationId instanceof Number number
                    ? number.longValue() : Long.valueOf(String.valueOf(rawConversationId));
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
            log.warn("解析会话级 Git 凭证失败（按全局处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    private static String reasonOf(GitRemoteGateway.CreateBranchResult result) {
        String message = result.message() == null ? "" : result.message();
        if (result.status() == GitRemoteGateway.CreateBranchStatus.REJECTED_DIVERGED) {
            return "远端已有同名任务分支但指向别的提交（分叉），平台不覆盖: " + message;
        }
        return message.isEmpty() ? result.status().name() : message;
    }

    /** 按归因给处置动作（对操作者直接可执行，而不是泛泛的「检查配置」）。 */
    private static String actionOf(GitTransportErrors.Kind kind) {
        return switch (kind) {
            case AUTH_FAILED -> "认证失败（重试不会自愈）：请到系统设置页检查 Git token 是否过期 / 无该仓库权限，"
                    + "Gitee 的用户名是否为真实账号";
            case REPO_NOT_FOUND -> "仓库不存在或当前账号无权限（私有库常回 404）：核对仓库地址与授权";
            case HOST_MISMATCH -> "已配令牌但 host 与仓库不匹配：检查设置页的 host 配置";
            case NOT_ALLOWED -> "仓库不在白名单内：先把该仓库加入设置页白名单";
            case NETWORK -> "出站网络异常：检查平台到该 host 的 DNS 与连通性";
            default -> "未能归因；请结合 lastError.message 与平台日志排查";
        };
    }

    private void applyPatch(Long taskId, Map<String, Object> patch) {
        try {
            gitTaskContextPort.patchContext(taskId, patch);
        } catch (Exception e) {
            // 写回失败只告警：下一轮会重扫（意图还在），但计数会失真——
            // 故这里必须 log.error 而不是 debug，否则「失败计数永远不涨、任务被无限缓办」无从发现
            log.error("远端任务分支记账写回失败（任务上下文）: taskId={}, keys={}",
                    taskId, patch.keySet(), e);
        }
    }

    private void recordEvent(Long taskId, TimelineEventCode code, Map<String, Object> payload) {
        try {
            taskTimelinePort.recordEvent(taskId, null, code.code(), AgentRole.SYSTEM, null,
                    new HashMap<>(payload));
        } catch (Exception e) {
            log.debug("记录远端分支事件失败: taskId={}, code={}, err={}", taskId, code, e.getMessage());
        }
    }

    /**
     * 落「待建分支」意图（供 {@code confirmPlan} 调用，<b>纯本地写，零网络 IO</b>）。
     *
     * <p><b>为什么放在本类而不是 confirmPlan 自己写</b>：键名与「什么算有待办」的判据
     * 必须只有一处（见 {@link GitRemoteBranchIntent}）。让 confirmPlan 自己拼 key 字符串，
     * 迟早与 job 读的那一份拼错一个字母——症状是「意图写了但 job 永远扫不到」，两边都不报错。</p>
     *
     * @param taskId      任务 ID
     * @param taskContext 该任务当前的 {@code context}（用于判断是否已是 git 任务 / 是否已有就绪值）
     */
    public void recordIntent(Long taskId) {
        if (taskId == null) {
            return;
        }
        // context 由本类自己取，不由调用方传入：调用方手里的快照可能是几行前的，
        // 而意图判定（有没有 repoUrl / 是否已就绪）必须基于**当前**值，
        // 否则会出现「刚被别人建成、这边又落一次意图」并且 job 白跑一轮
        Map<String, Object> taskContext = gitTaskContextPort.findContext(taskId);
        if (taskContext == null) {
            return;
        }
        if (!RepoDeclaration.fromContext(taskContext).hasRepoUrl()) {
            // 非 git 任务：不落意图。落了会让 job 每轮扫到一条永远建不成的任务
            return;
        }
        if (GitRemoteBranchIntent.readySha(taskContext) != null) {
            // 已经就绪：不重复落意图（否则 job 会白跑一轮，且幂等命中会被记成「又建成了」）
            return;
        }
        Map<String, Object> patch = new HashMap<>();
        patch.put(GitRemoteBranchIntent.KEY_INTENT, OffsetDateTime.now().toString());
        try {
            gitTaskContextPort.patchContext(taskId, patch);
            log.debug("已落远端任务分支待建意图: taskId={}", taskId);
        } catch (Exception e) {
            // 意图落不下不阻断确认（确认是用户显式动作，分支缺失会由派发前置/兜底拦截），
            // 但必须留痕：否则远端分支永远建不出来，而任务看起来正常推进
            log.error("落远端任务分支待建意图失败（确认继续，外部执行者派发将等不到分支）: taskId={}",
                    taskId, e);
        }
    }
}