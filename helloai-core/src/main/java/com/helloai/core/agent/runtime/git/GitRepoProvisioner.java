package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.core.agent.runtime.sandbox.WorkspaceDirectoryCleaner;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.runtime.workspace.WorkspaceProvisioner;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 平台代 clone（`GT-2`）：把任务仓库拉到宿主工作区目录，供沙箱以 {@code /workspace/repo} 看到。
 *
 * <h2>为什么是平台代 clone，而不是沙箱内 {@code git clone}</h2>
 * <p>预设镜像 {@code node:20-bookworm-slim} <b>不带 git</b>，且沙箱 {@code network-policy} 默认
 * {@code deny}（拉不到远端）。这不是配置疏漏，是设计前提：沙箱只负责执行、不负责取数。
 * 故字节由平台 JGit 写进任务级目录（{@code {workspace-root}/workspace-{W}/repo}；存量任务
 * 为 {@code task-{taskId}/repo}），再由既有卷挂载带进容器
 * ——挂的是<b>整个任务目录</b>，仓库自然落在 {@code /workspace/repo}，无需第二条挂载。
 *
 * <h2>为什么落点是 {@code repo/} 而不是工作区根</h2>
 * <p>{@code DeliverableReader} 在 {@code /workspace} 下按深度挑最新 {@code .md} 当交付物；
 * 仓库若铺在工作区根，{@code README.md} / {@code CLAUDE.md} 会被当成这次任务的产出
 * （`GT-2` 挂载点修正）。故仓库必须在一个子目录里，且交付物回读要跳过它。
 *
 * <h2>三个必须避开的坑（都已在本类里收口）</h2>
 * <ol>
 *   <li><b>失败必须清场</b>：clone 中途失败会留下半个 {@code .git}，而幂等判据是「
 *       {@code .git} 存在即已就位」⇒ 下次会把它当成「已经好了」直接返回，症状是
 *       「任务能跑、但改完 diff 全是缺失对象」。故失败路径一律删掉本次建的目录。</li>
 *   <li><b>白名单在落盘之前判</b>：先建目录再校验，等于给「拒绝」这个动作也留了一个可写副作用；
 *       重试一次就多一个空目录。</li>
 *   <li><b>{@code baseSha} 不可解析时不许降级到分支 HEAD</b>：降级会得到「看着成功、
 *       基线却是别的 commit」的仓库——之后所有 diff 都在与错的基线比，而且不报错。
 *       这里的选择是失败并说清原因（{@code depth=1} 的浅克隆看不到早期提交）。</li>
 * </ol>
 *
 * <p><b>生命周期</b>：本类只做「把仓库放到位」。目录何时删、任务终态怎么清，不在本类
 * （`release` 只销毁容器、不删宿主目录；目录回收见 {@code WorkspaceRetentionService}）。</p>
 */
@Component
public class GitRepoProvisioner {

    private static final Logger log = LoggerFactory.getLogger(GitRepoProvisioner.class);

    /** clone 超时（秒）：`GT-0` ③ 实测本仓全量 8.9s / 浅克隆 6.5s，120s 足够且能兜住弱网。 */
    private static final int CLONE_TIMEOUT_SECONDS = 120;

    private final GitProperties gitProperties;
    private final GitWorkspaceLocator locator;
    private final GitCredentialsProvider credentialsProvider;
    private final GitRepoConfigStore gitRepoConfigStore;
    private final GitTaskContextPort gitTaskContextPort;
    private final GitCredentialBindingService gitCredentialBindingService;
    private final WorkspaceProvisioner workspaceProvisioner;
    private final com.helloai.core.system.port.TaskWorkspacePort taskWorkspacePort;

    /** 测试 / 无设置页场景：白名单只走 yml。生产容器只注入下面的 public 构造器。 */
    GitRepoProvisioner(GitProperties gitProperties, GitWorkspaceLocator locator,
                       GitCredentialsProvider credentialsProvider) {
        this(gitProperties, locator, credentialsProvider, null, null, null, null, null);
    }

    GitRepoProvisioner(GitProperties gitProperties, GitWorkspaceLocator locator,
                       GitCredentialsProvider credentialsProvider,
                       GitRepoConfigStore gitRepoConfigStore) {
        this(gitProperties, locator, credentialsProvider, gitRepoConfigStore, null, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitRepoProvisioner(GitProperties gitProperties, GitWorkspaceLocator locator,
                              GitCredentialsProvider credentialsProvider,
                              GitRepoConfigStore gitRepoConfigStore,
                              GitTaskContextPort gitTaskContextPort,
                              GitCredentialBindingService gitCredentialBindingService,
                              WorkspaceProvisioner workspaceProvisioner,
                              com.helloai.core.system.port.TaskWorkspacePort taskWorkspacePort) {
        this.gitProperties = gitProperties;
        this.locator = locator;
        this.credentialsProvider = credentialsProvider;
        this.gitRepoConfigStore = gitRepoConfigStore;
        this.gitTaskContextPort = gitTaskContextPort;
        this.gitCredentialBindingService = gitCredentialBindingService;
        this.workspaceProvisioner = workspaceProvisioner;
        this.taskWorkspacePort = taskWorkspacePort;
    }

    /**
     * 给某个子任务准备一份<b>独立 clone</b>（`GT-8` 丙形态）。
     *
     * <h3>★为什么从平台仓本地 clone，而不是从远端</h3>
     * <p>远端再拉一次要 6.5s + 一次认证（`GT-0` ③），而平台仓已经在本地、且<b>已含该子任务的
     * {@code a{n}}</b>（由 {@link ExecutorBranchService} 在派发前置里先建）。故从本地路径 clone
     * 只做对象库复制，且刚建出来的 {@code a{n}} 一定在里面——<b>顺序不能倒</b>：先 clone 后建分支，
     * 出来的仓库里没有 {@code a{n}}，代提交会命中「执行者分支不存在」。</p>
     *
     * <h3>为什么 clone 完要显式 checkout 到 {@code a{n}}</h3>
     * <p>{@code clone} 只把 HEAD 放在默认分支（{@code master}）。执行方要「在 {@code a{n}} 上改」，
     * 否则它改完的文件在 {@code master} 的工作区里，而代提交写的是 {@code a{n}} 的 ref ⇒
     * 提交内容与 ref 说的不是一回事，且<b>两边都成功</b>。</p>
     *
     * <h3>已存在时为什么直接复用</h3>
     * <p>派发会重试（选人后掉线、进程重启、人工重派）。每次重试都重建 clone 会丢掉执行方已经写下的
     * 文件——那是「重派一次，之前做的白做」，且不报错。故 {@code .git} 在位即复用，与
     * {@link #ensureRepo} 的幂等口径一致。</p>
     *
     * @param taskId    任务 ID
     * @param subTaskId 子任务 ID
     * @param branch    执行方分支全名（{@code helloai/t{..}-s{..}-a{n}}；由派发前置先建好）
     * @return 结论（{@code ok()} 为 false 时<b>不得</b>放行派发）
     */
    public Result ensureExecutorClone(Long taskId, Long subTaskId, String branch) {
        if (!gitProperties.isEnabled()) {
            return new Result(Status.SKIPPED, null, null, "git 能力未启用（helloai.git.enabled=false）");
        }
        Path platformRepo = locator.repoDir(taskId);
        if (platformRepo == null) {
            return new Result(Status.SKIPPED, null, null, "无法定位平台仓（taskId=" + taskId + "）");
        }
        Path execRepo = locator.boundExecRepoDir(taskId, subTaskId);
        if (execRepo == null) {
            return new Result(Status.SKIPPED, null, null,
                    "无法定位执行方工作区（taskId=" + taskId + ", subTaskId=" + subTaskId + "）");
        }
        if (!GitPublishPolicy.isExecutorBranch(branch)) {
            return new Result(Status.REJECTED, execRepo, null,
                    "执行方工作区分支必须是执行者分支（helloai/t{..}-s{..}-a{n}），实际 " + branch);
        }
        if (isRepository(execRepo)) {
            // ★★★复用路径也要补边界（2026-11-29 真机第二次踩到，判据 40「能力位类缺陷第二形态」）
            //
            //   上一版只把 {@link #inheritShallowBoundary} 加在 {@link #cloneExecutor} 里，
            //   于是在「执行方工作区已存在」时**永远执行不到**：`isRepository()` 命中即 return
            //   ALREADY_PRESENT，clone 分支根本不进。实测后果是修复上线后重跑仍报
            //   `Missing commit 93785dc5...`，且日志里连一条 GitRepoProvisioner 记录都没有——
            //   看日志会误判成「修复没编译进去」，实际是「这段代码没被走到」。
            //
            //   为什么复用路径必然存在：沙箱按 subTask 复用（ADR-005），同个子任务返工/重跑时
            //   exec 目录**不重建**。而首次创建它的那次 clone 若是旧版本（无本方法）留下的，
            //   该目录就永久缺边界——`isRepository()` 的判据是「.git 存在即已就位」，
            //   恰恰把「残缺」当成了「就位」。补这一行才是幂等判据与真实状态对齐。
            //
            //   仅补边界、不重建仓库：目录里可能已有执行者本轮写的产物，重建=丢活儿。
            try {
                inheritShallowBoundary(platformRepo, execRepo);
            } catch (IOException e) {
                // 补不上就明确失败，不静默放行——放行的后果是代提交在链路最末端报一个
                // 与真实成因（边界缺失）相差很远的 `Missing commit`。
                return new Result(Status.FAILED, execRepo, null,
                        "执行方工作区复用前补浅克隆边界失败: " + execRepo + " (" + e.getMessage() + ")");
            }
            String head = headSha(execRepo);
            // ★info 而非 debug：这条是「代提交能不能成立」的唯一判据行。上一轮它藏在 debug 里，
            //   排障时 grep 结果为空，被误读成「provisioner 根本没被调用」，
            //   实际是走的就是这条复用分支——日志级别把一个「走了 A 分支」误报成「没走任何分支」。
            log.info("执行方工作区已在位，复用（已确保浅克隆边界）: taskId={}, subTaskId={}, dir={}, head={}",
                    taskId, subTaskId, execRepo, head);
            return new Result(Status.ALREADY_PRESENT, execRepo, head, "执行方工作区已在位");
        }
        return cloneExecutor(taskId, subTaskId, platformRepo, execRepo, branch);
    }

    /** 真正的「从平台仓 clone 到执行方目录 + 切到 a{n}」动作（失败一律清场）。 */
    private Result cloneExecutor(Long taskId, Long subTaskId, Path platformRepo, Path execRepo,
                                 String branch) {
        try {
            Files.createDirectories(execRepo.getParent());
        } catch (IOException e) {
            return new Result(Status.FAILED, execRepo, null,
                    "创建执行方工作区父目录失败: " + execRepo.getParent() + " (" + e.getMessage() + ")");
        }
        long start = System.currentTimeMillis();
        try (Git git = Git.cloneRepository()
                .setURI(platformRepo.toUri().toString())
                .setDirectory(execRepo.toFile())
                .setCloneAllBranches(true)
                .setCloneSubmodules(false)
                .setTimeout(CLONE_TIMEOUT_SECONDS)
                .call()) {
            Repository repository = git.getRepository();
            // 与平台仓同一套确定性配置：否则执行方 clone 里算出的 diff 会带宿主 autocrlf 的噪声，
            // 而平台仓那份是干净的 ⇒ 「同一个改动在两个仓库里结论不同」
            GitDeterministicConfig.apply(repository);
            // ★★必须继承浅克隆边界（2026-11-29 真机，代提交 `Missing commit <parent>` 的根因）
            //
            //   平台仓是 depth=1 浅克隆（GitProperties.cloneDepth 默认 1），`.git/shallow` 里记着
            //   边界提交 ce02f81。但**从这个浅克隆再 clone 一次，JGit 不会把边界写进新仓**——
            //   新仓 `rev-parse --is-shallow-repository` 返回 false（自称完整），可边界提交的
            //   **父对象根本不存在**。于是仓库进入一种最坏的状态：**自称完整、实际残缺**。
            //
            //   后果不是「clone 坏了」而是**建提交时才炸**：`ExecutorCommitService.applyRefUpdate`
            //   里 `RefUpdate.update()` 会调 `RevWalk.isMergedInto(expectedOld, newId)` 判快进，
            //   该判定要沿 parent 链走，一走到边界之外就抛
            //   `MissingObjectException: Missing commit 93785dc5...`。而在此之前
            //   `writeTree` / `CommitBuilder.insert` / `parseCommit(tip)` **全部成功**——
            //   所以失败点在链路最末端，报出来的原因与真实成因（浅克隆边界丢失）差得很远。
            //
            //   修法取「如实承认自己是浅克隆」而不是「force 覆盖 ref」：后者虽然也能过
            //   （实测 forceUpdate=true + CAS 得 FORCED），但它是让 JGit **跳过**这次检查，
            //   等于把「父链不完整」这个事实继续藏起来，下一个需要遍历历史的环节（合并、
            //   审计、merge-base）会以别的方式再炸一次。补回边界是让仓库说真话。
            inheritShallowBoundary(platformRepo, execRepo);
            // ★clone 只建 refs/remotes/origin/*，**不建本地分支**（探针实测：本地 heads 只有
            //   master，拿执行者分支名去 resolve 得 null）⇒ 直接 checkout 会抛
            //   RefNotFoundException。必须显式从远端跟踪引用建本地分支，否则代提交随后会命中
            //   「执行者分支不存在」——而它明明刚建过（在平台仓里建的）。
            String remoteRef = Constants.R_REMOTES + "origin/" + branch;
            if (repository.resolve(remoteRef) == null) {
                throw new IOException("平台仓里没有该执行者分支的远端跟踪引用（源仓未含 " + branch
                        + "？clone 早于建分支？）: " + remoteRef);
            }
            git.checkout().setCreateBranch(true).setName(branch).setStartPoint(remoteRef).call();
            // ★必须与平台仓（{@link #cloneInto}）同一套收尾：{@code apply} 只管索引侧，
            //   {@code clone()} 已按宿主 autocrlf 把字节**落盘**了 —— 两个都做才叫「同构」。
            //   只做 apply 的实测后果（2026-11-28 真机）：执行方 `git status` 报 2355 个文件
            //   全被修改（767456 增 / 767456 删，数量相等 = 纯换行噪声），
            //   而 {@code git diff --ignore-all-space} 为 0 ⇒ 审计会把「agent 什么都没改」
            //   读成「agent 把整个仓库改了一遍」。这正是 `G-058`，平台仓那条路径修过，
            //   执行方这条漏了。
            // ★顺序也不能挪：checkout 会把工作区再写一遍，归一化必须排在它之后。
            GitDeterministicConfig.NormalizeResult normalized =
                    GitDeterministicConfig.normalizeWorktree(repository);
            if (normalized.changed() || normalized.skipped() > 0) {
                // 与平台仓同口径：skipped>0 是「本次 diff 为什么不是 0」的唯一线索，不静默
                log.info("执行方工作区行尾归一化: taskId={}, subTaskId={}, scanned={}, rewritten={}, skipped={}",
                        taskId, subTaskId, normalized.scanned(), normalized.rewritten(), normalized.skipped());
            }
            String head = headSha(repository);
            log.info("执行方工作区就绪: taskId={}, subTaskId={}, dir={}, branch={}, head={}, cost={}ms",
                    taskId, subTaskId, execRepo, branch, head, System.currentTimeMillis() - start);
            return new Result(Status.CLONED, execRepo, head, "执行方工作区 clone 完成");
        } catch (GitAPIException | IOException | RuntimeException e) {
            deleteQuietly(execRepo);
            log.warn("执行方工作区 clone 失败，已清场: taskId={}, subTaskId={}, dir={}, cause={}",
                    taskId, subTaskId, execRepo, e.toString());
            return new Result(Status.FAILED, execRepo, null,
                    "执行方工作区 clone 失败（源=" + platformRepo + "，分支=" + branch + "）: "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 就位结果状态（每一项都对应一种下一步动作，不合并）。 */
    public enum Status {
        /** 本次 clone 成功。 */
        CLONED,
        /** 目录里已有仓库（幂等命中，未重复 clone）。 */
        ALREADY_PRESENT,
        /** 前置条件不满足（功能未开 / 没配工作区根）——不是错误，是「这条链路没启用」。 */
        SKIPPED,
        /** 声明不合规（没写地址 / 地址不在白名单）——**拒绝**，且不产生任何落盘副作用。 */
        REJECTED,
        /** 真的试了但失败（网络 / 认证 / 基线不可解析 / 配置写盘）。 */
        FAILED
    }

    /**
     * 就位结果。
     *
     * @param status  状态
     * @param repoDir 仓库目录（{@code SKIPPED} / {@code REJECTED} 可能为 null）
     * @param headSha 就位后的 HEAD（{@code CLONED} / {@code ALREADY_PRESENT} 时非 null）
     * @param message 人可读原因（成功时为摘要；失败时是排障的唯一线索，含原始 cause）
     */
    public record Result(Status status, Path repoDir, String headSha, String message) {

        /** 仓库是否已可用（只有这两种状态才能继续往下走）。 */
        public boolean ok() {
            return status == Status.CLONED || status == Status.ALREADY_PRESENT;
        }
    }

    /**
     * 确保任务仓库在位（幂等）。
     *
     * <p>调用时机：<b>沙箱建立之前</b>——卷挂载发生在容器创建那一刻，clone 晚于它，容器里就看不到仓库
     * （要等下一个容器）。故派发前置（`GT-5`）是本方法的自然调用点。</p>
     *
     * @param taskId 任务 ID（决定落点 {@code {root}/workspace-{W}} 或存量
     *               {@code {root}/task-{taskId}}，null ⇒ SKIPPED）
     * @param decl   仓库声明（{@code repoUrl} 是唯一必要项）
     * @return 结果（不抛异常：失败也是结果，调用方据 {@link Result#ok()} 决定是否派发）
     */
    public Result ensureRepo(Long taskId, RepoDeclaration decl) {
        if (!gitProperties.isEnabled()) {
            return new Result(Status.SKIPPED, null, null,
                    "git 能力未启用（helloai.git.enabled=false）");
        }
        String repoUrl = decl == null ? null : decl.repoUrl();
        if (repoUrl == null || repoUrl.isBlank()) {
            return new Result(Status.REJECTED, locator.boundRepoDir(taskId), null,
                    "任务未声明仓库地址（context.repoUrl）");
        }
        // GT-14：首个带 repoUrl 的新任务自动建档（project / workspace / 回填 task.workspace_id）。
        // 存量任务没有建档标记，保持旧路径（不搬 55M、不重复 clone）。
        WorkspaceProvisioner.Result provisioned = maybeProvisionWorkspace(taskId, decl);
        if (provisioned != null && !provisioned.bound()) {
            return new Result(Status.REJECTED, locator.boundRepoDir(taskId), null,
                    "项目工作区建档失败（fail-close）: " + provisioned.message());
        }
        // ★写路径用 boundRepoDir（不判存在）：首次 clone 前目录必然不存在，
        //   带存在性判定的读路径会回退旧路径，导致 clone 落点与读取点分叉
        Path repoDir = locator.boundRepoDir(taskId);
        if (repoDir == null) {
            return new Result(Status.SKIPPED, null, null,
                    "无法定位任务仓库目录（taskId=" + taskId + "，检查 SANDBOX_VOLUME_WORKSPACE_ROOT）");
        }
        // G-060：会话级凭证绑定 = 用户对该仓库的显式授权，优先于全局白名单
        CredentialsProvider override = boundProvider(taskId, repoUrl);
        // 白名单在落盘之前判：拒绝动作不得留下可写副作用
        boolean allowed = override != null || (gitRepoConfigStore == null
                ? gitProperties.isAllowed(repoUrl) : gitRepoConfigStore.isAllowed(repoUrl));
        if (!allowed) {
            return new Result(Status.REJECTED, repoDir, null,
                    "仓库未授权（全局白名单不含它，当前会话也未绑定凭证）: " + repoUrl);
        }
        if (isRepository(repoDir)) {
            String head = headSha(repoDir);
            log.debug("任务仓库已在位，跳过 clone: taskId={}, dir={}, head={}", taskId, repoDir, head);
            return new Result(Status.ALREADY_PRESENT, repoDir, head, "仓库已在位");
        }
        return cloneInto(taskId, repoDir, decl, override);
    }

    /**
     * 按建档标记决定是否自动建 project / workspace（`GT-14`）。
     *
     * @return {@code null} = 本任务不走自动建档（存量任务 / 已绑定 / 未打标记），继续旧路径
     */
    private WorkspaceProvisioner.Result maybeProvisionWorkspace(Long taskId, RepoDeclaration decl) {
        if (workspaceProvisioner == null || taskWorkspacePort == null || taskId == null) {
            return null;
        }
        Long bound = taskWorkspacePort.findWorkspaceIdByTaskId(taskId);
        if (bound != null) {
            return null;
        }
        Map<String, Object> context = taskContext(taskId);
        if (context == null
                || !Boolean.TRUE.equals(context.get(RepoDeclaration.KEY_WORKSPACE_AUTO))) {
            return null;
        }
        Object conversationId = context.get("conversationId");
        Long conversation = conversationId instanceof Number number ? number.longValue() : null;
        return workspaceProvisioner.ensure(taskId, decl.repoUrl(), decl.branchName(), conversation);
    }

    /** 任务上下文（端口缺席时返回 null：测试 / 裁剪场景保持旧行为）。 */
    private Map<String, Object> taskContext(Long taskId) {
        if (gitTaskContextPort == null || taskId == null) {
            return null;
        }
        try {
            return gitTaskContextPort.findContext(taskId);
        } catch (RuntimeException e) {
            log.warn("读取任务上下文失败（按非建档任务处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    /** 真正的 clone 动作（失败一律清场）。 */
    private Result cloneInto(Long taskId, Path repoDir, RepoDeclaration decl,
                             CredentialsProvider override) {
        try {
            Files.createDirectories(repoDir);
        } catch (IOException e) {
            return new Result(Status.FAILED, repoDir, null,
                    "创建工作区目录失败: " + repoDir + " (" + e.getMessage() + ")");
        }
        long start = System.currentTimeMillis();
        try (Git git = clone(repoDir, decl, override)) {
            Repository repository = git.getRepository();
            // 确定性配置必须在任何 diff / status 之前写入（否则那一轮结论已带上宿主 autocrlf 的影响）
            GitDeterministicConfig.apply(repository);
            String head = applyBaseSha(git, decl.baseSha());
            // ★必须在 applyBaseSha 之后：它的 checkout 会把工作区再写一遍，早做会被冲掉（G-058）
            GitDeterministicConfig.NormalizeResult normalized =
                    GitDeterministicConfig.normalizeWorktree(repository);
            if (normalized.changed() || normalized.skipped() > 0) {
                // 不静默：skipped>0 意味着工作区确有与基准不同的内容（真实改动或二进制），
                // 归一化刻意放过了它们——这个数字是「为什么这次 diff 不是 0」的唯一线索
                log.info("工作区行尾归一化: taskId={}, scanned={}, rewritten={}, skipped={}",
                        taskId, normalized.scanned(), normalized.rewritten(), normalized.skipped());
            }
            log.info("任务仓库 clone 完成: taskId={}, dir={}, branch={}, head={}, cost={}ms",
                    taskId, repoDir, decl.branchName(), head, System.currentTimeMillis() - start);
            return new Result(Status.CLONED, repoDir, head, "clone 完成");
        } catch (BaseShaUnresolvableException e) {
            deleteQuietly(repoDir);
            log.warn("任务仓库 clone 后基线不可解析，已清场: taskId={}, dir={}, err={}",
                    taskId, repoDir, e.getMessage());
            return new Result(Status.FAILED, repoDir, null, e.getMessage());
        } catch (GitAPIException | IOException | RuntimeException e) {
            deleteQuietly(repoDir);
            log.warn("任务仓库 clone 失败，已清场: taskId={}, dir={}, cause={}",
                    taskId, repoDir, e.toString());
            return new Result(Status.FAILED, repoDir, null, describeCloneFailure(e, decl.repoUrl()));
        }
    }

    /**
     * clone 失败文案：<b>认证失败必须点名「凭证」</b>（`GT-7` 验收判据）。
     *
     * <p><b>为什么不直接透出 {@code TransportException}</b>：JGit 对私有仓库的失败统一报
     * {@code Authentication is required}，这句话让人以为「这个仓库要登录」，
     * 但真实原因可能是「配了凭证、环境变量却是空的」——两种情况的处置动作完全不同
     * （配凭证 / 注入环境变量），而原始文案里一个字的提示都没有。`GT-5` 的分级判据正是靠
     * 这段文案区分「配置类不可自愈」与「网络类可重试」。</p>
     */
    private String describeCloneFailure(Exception e, String repoUrl) {
        if (GitCredentialsProvider.isAuthenticationFailure(e)) {
            GitProperties.Credential credential = gitProperties.findCredential(repoUrl);
            String hint = credential == null
                    ? "该地址未配置凭证（helloai.git.credentials），若仓库是私有的请配一条并注入环境变量"
                    : "已配置凭证条目但远端仍拒绝认证：请核对环境变量 "
                            + credential.getSecretRef() + " 的值与账号权限（Gitee 需在 secretRef 里写 "
                            + "真实用户名:token，默认用户名 oauth2 只适用 GitHub / GitLab）";
            return "clone 失败（凭证问题，重试不会自愈）: " + hint
                    + "；原始错误: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return "clone 失败: " + e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    /**
     * 执行 clone（浅克隆单分支）。
     *
     * <p>{@code setCloneAllBranches(false)} 与 {@code setDepth} 必须同时给：只给 depth 而全分支克隆时，
     * JGit 仍会为每个分支建 ref，浅克隆的意义就没了（`GT-0` ③：{@code --single-branch} 无收益，
     * 但<b>与 depth 组合</b>才是「只要这一条」的正确形态）。</p>
     */
    private Git clone(Path repoDir, RepoDeclaration decl, CredentialsProvider override)
            throws GitAPIException {
        var command = Git.cloneRepository()
                .setURI(decl.repoUrl())
                .setDirectory(repoDir.toFile())
                .setCloneAllBranches(false)
                .setCloneSubmodules(false)
                .setTimeout(CLONE_TIMEOUT_SECONDS);
        int depth = gitProperties.getCloneDepth();
        if (depth > 0) {
            command.setDepth(depth);
        }
        if (decl.branchName() != null && !decl.branchName().isBlank()) {
            // 只声明了基线 sha、没声明分支时克隆默认分支：sha 的锁定交给 applyBaseSha
            command.setBranch(decl.branchName());
        }
        // `GT-7`：凭证由唯一的 GitCredentialsProvider 挂载（与 ls-remote / push 同源）
        return credentialsProvider.applyTo(command, decl.repoUrl(), override).call();
    }

    /**
     * 解析任务来源会话上的仓库级凭据（`G-060`）；未绑定返回 {@code null}（回落全局）。
     */
    private CredentialsProvider boundProvider(Long taskId, String repoUrl) {
        if (taskId == null || gitTaskContextPort == null) {
            return null;
        }
        try {
            // ★不能用 findContextText：该端只接受字符串，而 task.context.conversationId 是
            //   JSONB 数字（Long）⇒ 会被判成「未声明」，绑定凭证永远解析不到。
            java.util.Map<String, Object> context = gitTaskContextPort.findContext(taskId);
            Object raw = context == null ? null : context.get("conversationId");
            if (raw == null) {
                return null;
            }
            Long conversationId = raw instanceof Number number
                    ? number.longValue() : Long.valueOf(String.valueOf(raw).trim());
            GitCredentialBindingService.Bound bound = gitCredentialBindingService.resolve(
                    conversationId, null, repoUrl);
            if (bound == null) {
                return null;
            }
            String username = bound.username() == null || bound.username().isBlank()
                    ? "oauth2" : bound.username().trim();
            return new UsernamePasswordCredentialsProvider(username, bound.token());
        } catch (Exception e) {
            log.warn("解析会话级 Git 凭证失败（按全局处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    /**
     * 同包协作入口：把任务级凭证解析结果交给 {@link WorkspaceRepoGateway}，
     * 让拆解前 fetch 与 clone 使用同一套「会话级优先、全局兜底」规则。
     */
    CredentialsProvider taskCredentials(Long taskId, String repoUrl) {
        return boundProvider(taskId, repoUrl);
    }

    /**
     * 把 HEAD 锁到声明的基线 sha。
     *
     * @return 生效的 HEAD sha
     * @throws BaseShaUnresolvableException 声明的 sha 不在克隆结果里（浅克隆看不到早期提交）
     */
    private String applyBaseSha(Git git, String baseSha) throws IOException, GitAPIException,
            BaseShaUnresolvableException {
        Repository repository = git.getRepository();
        if (baseSha == null || baseSha.isBlank()) {
            return headSha(repository);
        }
        ObjectId target = repository.resolve(baseSha);
        // 全零 ObjectId 是「可解析但不存在」：JGit 的 resolve 会把它当合法 sha 返回，
        // 直到 checkout 才炸成 "Missing unknown 000..."——那一步报出来的原因会指向 clone 失败，
        // 与真实原因（基线不在浅克隆里）差得很远，故在这里提前判掉
        if (target == null || ObjectId.zeroId().equals(target)) {
            throw new BaseShaUnresolvableException("声明的 baseSha 不在克隆结果里（depth="
                    + gitProperties.getCloneDepth() + " 的浅克隆通常看不到早期提交）: " + baseSha);
        }
        String head = headSha(repository);
        if (!target.getName().equals(head)) {
            // 不降级到分支 HEAD：静默用错基线，之后所有 diff 都在与错的 commit 比，且不报错
            try {
                git.checkout().setName(target.getName()).call();
            } catch (GitAPIException | RuntimeException e) {
                // 解析得到 ≠ 对象齐全：浅克隆下该提交的 tree/blob 可能没拉下来。
                // 归到「基线不可用」而不是「clone 失败」——两种原因的下一步动作完全不同
                // （前者要加深度或换声明，后者要看网络 / 认证）
                throw new BaseShaUnresolvableException("声明的 baseSha 无法检出（depth="
                        + gitProperties.getCloneDepth() + " 的浅克隆缺少该提交的对象）: "
                        + baseSha + " (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            }
            log.debug("任务仓库已切到声明基线: baseSha={} (原 HEAD={})", target.getName(), head);
        }
        return headSha(repository);
    }

    /** 基线不可解析（专用异常，用于与「clone 本身失败」分开报）。 */
    private static final class BaseShaUnresolvableException extends Exception {
        BaseShaUnresolvableException(String message) {
            super(message);
        }
    }

    /** 目录里是否已有一个可用仓库。 */
    private static boolean isRepository(Path repoDir) {
        return Files.isDirectory(repoDir.resolve(".git"));
    }

    /** 当前 HEAD sha；打不开仓库 / 无提交 ⇒ null（不抛异常，调用方只用于展示）。 */
    private static String headSha(Path repoDir) {
        try (Git git = Git.open(repoDir.toFile())) {
            return headSha(git.getRepository());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String headSha(Repository repository) throws IOException {
        ObjectId head = repository.resolve("HEAD");
        return head == null ? null : head.getName();
    }

    /**
     * 把源仓的浅克隆边界复制到目标仓（`GT-4` 丙形态代提交 `Missing commit <parent>` 的修法）。
     *
     * <p><b>为什么必须显式复制</b>：平台仓是 {@code cloneDepth=1} 的浅克隆，{@code .git/shallow}
     * 里记着边界提交。从它再 clone 一次时，<b>JGit 不会把边界写进新仓</b>——新库
     * {@code rev-parse --is-shallow-repository} 返回 {@code false}，可边界提交的父对象根本不存在。
     * 仓库于是处于「自称完整、实际残缺」的状态，而这比明确报「我是浅克隆」危险得多：
     * 所有**只读当前提交**的操作（{@code writeTree} / {@code insert} / {@code parseCommit(tip)}）
     * 都正常，直到 {@link org.eclipse.jgit.lib.RefUpdate#update()} 里
     * {@code RevWalk.isMergedInto} 需要沿 parent 链走，才抛 {@code MissingObjectException}——
     * 失败点落在链路最末端，报出的原因与真实成因差得很远。</p>
     *
     * <p><b>为什么不是「没边界就跳过」</b>：源仓不是浅克隆时目标仓本来就不需要边界，
     * 那是正常情形而非「信息缺失」；分成两路会把「源仓异常」也一并静默掉。
     * 故判据只有一条：<b>源有边界就抄，源没有就什么都不做</b>。</p>
     *
     * <p><b>失败为什么必须抛</b>：抄不动等于目标仓仍是「自称完整、实际残缺」，
     * 后续一定在建提交时炸；此时外层 {@code catch} 会清场并返回可读原因，
     * 比放行到一个必然会失败、且失败原因指向别处的状态要好。</p>
     *
     * @param sourceRepo 源仓（平台仓，浅克隆方）
     * @param targetRepo 目标仓（执行方 clone，需要继承边界）
     */
    static void inheritShallowBoundary(Path sourceRepo, Path targetRepo) throws IOException {
        Path sourceShallow = sourceRepo.resolve(".git").resolve("shallow");
        if (!Files.isRegularFile(sourceShallow)) {
            // 源仓不是浅克隆 ⇒ 目标仓对象本就齐全，无需边界（正常路径，不是异常）
            return;
        }
        List<String> boundaries = Files.readAllLines(sourceShallow, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        if (boundaries.isEmpty()) {
            return;
        }
        Path targetShallow = targetRepo.resolve(".git").resolve("shallow");
        // ★无条件覆盖，不做「已存在就跳过」：复用路径上目标仓可能带着一份**过期的**边界
        //   （平台仓重建后边界提交换了 sha）。跳过会让新旧边界并存或残留旧边界，
        //   症状仍是 `Missing commit`，但这次缺的是新边界——比没有边界更难查。
        Files.createDirectories(targetShallow.getParent());
        Files.write(targetShallow, boundaries, StandardCharsets.UTF_8);
        log.info("执行方仓已对齐浅克隆边界（否则代提交会在 RefUpdate 判快进时 MissingObject）: "
                        + "source={}, target={}, boundaries={}",
                sourceRepo, targetRepo, boundaries.size());
    }

    /**
     * 删除本次建的目录（递归）——统一走 {@link WorkspaceDirectoryCleaner}，此处不再保留第二份实现。
     *
     * <p><b>为什么不再自带一份</b>：清场与「宿主目录回收」是同一条删除语义（先清只读位、删不掉必须留痕），
     * 两处各写一份时最常见的形态是只给其中一处加了只读位处理，于是 Windows 上只有一条路径能删干净，
     * 而失败只表现为「目录还在」。清场的额外要求（只删失败那一次建的这一层、不向上删任务目录）
     * 由调用方把路径算准来保证，不靠本方法判断。</p>
     */
    private static void deleteQuietly(Path dir) {
        WorkspaceDirectoryCleaner.deleteRecursively(dir, "clone-cleanup");
    }
}
