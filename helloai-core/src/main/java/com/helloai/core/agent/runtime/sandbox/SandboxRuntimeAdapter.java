package com.helloai.core.agent.runtime.sandbox;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.runtime.sandbox.impl.SandboxSpecMapper;
import com.helloai.core.agent.runtime.sandbox.impl.SkillPackageInstaller;
import com.helloai.core.agent.tool.ToolInvocationContext;
import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 沙箱执行适配层（`SL-8`）：把老的「一个 {@code Long}」签名映射成 {@link WorkspaceRef}。
 *
 * <p><b>为什么存在</b>：{@link SandboxExecutionService} 的消费者传的是子任务 ID / 会话 ID /
 * {@code null}，语义由上下文决定。把「ID → 作用域」的猜测收拢到这一层，运行时实现
 * （{@code OpenSandboxRuntime}）就不再需要 {@code SubTaskQueryPort}——这是去查库依赖的
 * 唯一正确落点：<b>只有适配层允许查库</b>。</p>
 *
 * <p><b>也是唯一的实现装配点（`SL-9`）</b>：本类按接口拿 {@link SandboxRuntime}，技能注入则直接
 * 委托 {@link SkillPackageInstaller}（SDK 专属步骤，没有第二个实现）。除本类外，上层只认
 * {@link SandboxExecutionService}。</p>
 *
 * <p><b>解析顺序（{@link #toRef}）</b>：</p>
 * <ol>
 *   <li>{@code contextId == null} ⇒ 一次性句柄（{@link WorkspaceRef#oneShot}）；</li>
 *   <li>复用关闭 ⇒ 一次性句柄（保持「关闭复用即回落一次性语义」的既有配置口径）；</li>
 *   <li>执行链已绑定 {@code taskId}（`SL-8` 透传）⇒ 直接构造任务级句柄，<b>不查库</b>——
 *       绑定的值来自执行链自身，比二次查库更准；</li>
 *   <li>其余（turn 末释放 / 无绑定调用）⇒ {@link SandboxScopes} 解析（带 LRU，唯一查库点）。</li>
 * </ol>
 *
 * <p><b>作用域回滚</b>：{@code helloai.sandbox.opensandbox.scope=subtask} ⇒ 子任务级句柄，不查库
 * （行为回到  前）。</p>
 *
 * <p><b>workspace 绑定（`GT-14`）</b>：任务行带 {@code workspace_id} 时，任务级句柄改为
 * {@link WorkspaceRef#workspace}——挂载根随之变成 {@code workspace-{W}}，与平台仓 / 执行方
 * clone 的落点同根；未绑定的（存量任务）仍走 {@code task-{T}}。{@code workspace_id} 由
 * {@link TaskWorkspacePort} 提供（system 端口、agent 实现、进程内缓存）。</p>
 *
 * <p><b>为什么 {@code taskId} 优先于查库</b>：`SL-1` 起槽键是任务级，若每条命令都查一次
 * 「子任务属于哪个任务」，一次 20 轮执行就是 20 次额外查询；执行链本来就知道 {@code taskId}
 * （{@code RuntimeTurnExecutor} / {@code BusinessSurfaceLoopRunner} 都持有），透传一次即可。</p>
 */
@Slf4j
@Component
public class SandboxRuntimeAdapter implements SandboxExecutionService {

    /** 列目录深度：{@code /workspace/x.md} 与 {@code /workspace/out/x.md} 都要看见（对齐原 maxdepth 2）。 */
    private static final int LIST_DEPTH = 2;

    private final SandboxRuntime runtime;
    private final SkillPackageInstaller skillInstaller;
    private final SandboxScopes scopes;
    private final OpenSandboxProperties properties;
    private final TaskWorkspacePort taskWorkspacePort;

    /**
     * Spring 装配入口（本类另有测试专用构造器，必须显式指明用哪个）。
     *
     * <p>不加 {@code @Autowired} 时 Spring 找不到唯一的候选构造器，会退回去找无参构造器，
     * 结果是 {@code No default constructor found}、整个应用上下文起不来（启动实测踩到过）。</p>
     */
    @Autowired
    public SandboxRuntimeAdapter(SandboxRuntime runtime, SkillPackageInstaller skillInstaller,
                                 SandboxScopes scopes, OpenSandboxProperties properties,
                                 TaskWorkspacePort taskWorkspacePort) {
        this.runtime = runtime;
        this.skillInstaller = skillInstaller;
        this.scopes = scopes;
        this.properties = properties;
        this.taskWorkspacePort = taskWorkspacePort;
    }

    /** 测试专用：无 workspace 通道，任务句柄恒走 {@code task-{T}}（等价改造前行为）。 */
    SandboxRuntimeAdapter(SandboxRuntime runtime, SkillPackageInstaller skillInstaller,
                          SandboxScopes scopes, OpenSandboxProperties properties) {
        this(runtime, skillInstaller, scopes, properties, null);
    }

    @Override
    public ExecuteResponse execute(Long subTaskId, String command, Integer timeoutSeconds) {
        return execute(subTaskId, null, command, timeoutSeconds, SandboxCallOrigin.EXECUTOR, 0);
    }

    @Override
    public ExecuteResponse execute(Long subTaskId, SandboxSpec spec, String command,
                                   Integer timeoutSeconds) {
        return execute(subTaskId, spec, command, timeoutSeconds, SandboxCallOrigin.EXECUTOR, 0);
    }

    @Override
    public ExecuteResponse execute(Long subTaskId, SandboxSpec spec, String command,
                                   Integer timeoutSeconds, SandboxCallOrigin origin, int round) {
        return runtime.exec(toRef(subTaskId), spec, command, timeoutSeconds, origin, round);
    }

    /**
     * `GT-8` 验收机：按显式 {@code taskId} 执行，<b>不走 {@link #toRef} 的身份分面</b>。
     *
     * <p>理由见接口方法 javadoc：验收机不在工具循环里，ThreadLocal 未绑定，走分面会落到
     * 另一个容器（`RV-15` 同一个坑）。</p>
     */
    @Override
    public ExecuteResponse executeForTask(Long taskId, Long subTaskId, String specName,
                                          String command, Integer timeoutSeconds) {
        if (taskId == null) {
            return new ExecuteResponse("验收机执行缺少 taskId（无法定位任务级工作区）",
                    ExecuteResponse.EXIT_CODE_ERROR, false);
        }
        if (command == null || command.isBlank()) {
            return new ExecuteResponse("验收命令为空", ExecuteResponse.EXIT_CODE_ERROR, false);
        }
        SpecResolution spec = resolveSpecName(specName);
        if (spec.error() != null) {
            return spec.error();
        }
        // 与 writeReviewerArtifact 同一回落口径：scope=subtask 回滚模式下工作区是子任务级的，
        // 强行用任务级槽会让命令跑在另一份工作区上。回滚模式是过渡形态，跟它保持一致即可。
        WorkspaceRef ref = taskScopeEnabled() || subTaskId == null
                ? taskRef(taskId, subTaskId, false)
                : WorkspaceRef.subtask(subTaskId);
        return runtime.exec(ref, spec.spec(), command, timeoutSeconds, SandboxCallOrigin.PLATFORM, 0);
    }

    @Override
    public ExecuteResponse executeWithSpecName(Long subTaskId, String specName, String command,
                                               Integer timeoutSeconds, SandboxCallOrigin origin, int round) {
        SpecResolution resolved = resolveSpecName(specName);
        if (resolved.error() != null) {
            return resolved.error();
        }
        return execute(subTaskId, resolved.spec(), command, timeoutSeconds, origin, round);
    }

    /**
     * 规格名 → {@link SandboxSpec}（`executeForTask` / `executeWithSpecName` 共用）。
     *
     * <p>名字声明了却找不到时返回错误而不是默认规格：声明 java 却在 python 镜像里跑，
     * 会以 {@code command not found} 结束并被误读成代码问题。</p>
     */
    private SpecResolution resolveSpecName(String specName) {
        if (specName == null || specName.isBlank()) {
            return new SpecResolution(null, null);
        }
        OpenSandboxProperties.Spec preset = properties.findSpecPreset(specName.trim());
        if (preset == null) {
            return new SpecResolution(null, new ExecuteResponse("声明的沙箱规格不存在: " + specName
                    + "（检查 helloai.sandbox.opensandbox.spec-presets）",
                    EXIT_CODE_SPEC_NOT_FOUND, false));
        }
        return new SpecResolution(SandboxSpecMapper.toDomain(preset), null);
    }

    private record SpecResolution(SandboxSpec spec, ExecuteResponse error) {
    }

    @Override
    public void release(Long subTaskId) {
        if (subTaskId == null) {
            return;
        }
        // 释放路径按「作用域的全部规格」清（不带指纹），与既有 release(subTaskId) 语义一致
        runtime.release(toRef(subTaskId));
    }

    @Override
    public void releaseByTask(Long taskId) {
        if (taskId == null) {
            return;
        }
        // 绑定 workspace 的任务，容器槽挂在 workspace-{W} 上；未绑定的仍挂在 task-{T} 上。
        // 两条都释放一次：bind 发生在首个容器创建之前，正常不会两种都在册，但释放是幂等且便宜的，
        // 漏一条的后果是「任务已终态、容器还在池里」——只能靠空闲 TTL 兜底
        Long workspaceId = workspaceIdOf(taskId);
        if (workspaceId != null) {
            runtime.release(WorkspaceRef.workspace(workspaceId, null));
        }
        runtime.release(WorkspaceRef.task(taskId, null));
        // 作用域缓存同步失效：任务已终结，「子任务 ID ⇒ task:{taskId}」的旧解析不应再命中
        scopes.invalidateTask(taskId);
    }

    /**
     * `GT-2` 宿主目录回收的前置判据：容器是否还在池里。
     *
     * <p>按任务句柄问，<b>不带规格指纹、不限访问意图</b>——执行者与核验者各有一个槽，
     * 两个都算「在用」。交由运行时实现判定，本层不做任何推断。</p>
     */
    @Override
    public boolean hasActiveTaskWorkspace(Long taskId) {
        if (taskId == null) {
            return false;
        }
        Long workspaceId = workspaceIdOf(taskId);
        if (workspaceId != null
                && runtime.hasActiveSlot(WorkspaceRef.workspace(workspaceId, null))) {
            return true;
        }
        return runtime.hasActiveSlot(WorkspaceRef.task(taskId, null));
    }

    /**
     * 该共享工作区是否有在册容器（回收 {@code workspace-{W}} 前的硬前置，`GT-14`）。
     *
     * <p>与 {@link #hasActiveTaskWorkspace(Long)} 同一条「问容器、不推断」的口径：绑定同一
     * workspace 的任一任务仍在容器里，目录就不能删。</p>
     */
    @Override
    public boolean hasActiveWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return false;
        }
        return runtime.hasActiveSlot(WorkspaceRef.workspace(workspaceId, null));
    }

    @Override
    public List<WorkspaceEntry> listWorkspaceFiles(Long subTaskId, String dir) {
        if (subTaskId == null) {
            return List.of();
        }
        return runtime.listFiles(toRef(subTaskId), dir, LIST_DEPTH);
    }

    @Override
    public SkillInstallResult installSkillPackage(Long subTaskId, SandboxSpec spec,
                                                  String packageName, String version) {
        if (subTaskId == null) {
            return SkillInstallResult.fail("subTaskId must not be null when installing a skill package");
        }
        return skillInstaller.install(toRef(subTaskId), spec, packageName, version);
    }

    @Override
    public SandboxArtifact readArtifact(Long subTaskId, String path, int maxBytes) {
        if (subTaskId == null) {
            return null;
        }
        return runtime.readFile(toRef(subTaskId), path, maxBytes);
    }

    @Override
    public boolean writeArtifact(Long subTaskId, String path, byte[] content) {
        if (subTaskId == null || path == null || content == null || !path.startsWith("/")) {
            return false;
        }
        // `RV-14`：句柄走 toRef 同一身份分面（reviewer → 任务级只读槽容器、executor → 可写容器），
        // stage-in 写进的是调用者本人随后执行命令的那个沙箱。
        return runtime.writeFile(toRef(subTaskId), path, content);
    }

    @Override
    public boolean writeReviewerArtifact(Long taskId, Long subTaskId, String path, byte[] content) {
        if (taskId == null || subTaskId == null || path == null || content == null || !path.startsWith("/")) {
            return false;
        }
        // `RV-15` F1 修正口径：复用关闭的一次性语义下没有可持久容器可写——
        // EPHEMERAL_VERIFY 句柄不 pooled()，writeFile 首闸必然 false，直接判不支持（不假装能写）。
        if (!properties.isReuseEnabled()) {
            return false;
        }
        // `RV-15` F2 不变量：与 run_in_sandbox（spec=null）同用全局默认规格，落 task:{taskId} 默认指纹槽。
        // scope=subtask 回滚模式：物化进子任务级槽（turn 末释放；该模式下审核/执行本就各自 turn 内）。
        if (!taskScopeEnabled()) {
            return runtime.writeFile(WorkspaceRef.subtask(subTaskId), path, content);
        }
        // 默认口径：reviewer 任务级只读槽（`SL-10` 只读卷只封 /workspace，/tmp/staged 四形态可写）
        return runtime.writeFile(taskRef(taskId, subTaskId, true), path, content);
    }

    /**
     * 上下文 ID → 工作区句柄（解析顺序见类 javadoc）。
     *
     * @param contextId 子任务 ID / 会话技能 scopeId / {@code null}
     * @return 句柄；{@code contextId == null} ⇒ 一次性句柄
     */
    WorkspaceRef toRef(Long contextId) {
        if (contextId == null) {
            return WorkspaceRef.oneShot(null);
        }
        if (!properties.isReuseEnabled()) {
            return WorkspaceRef.oneShot(contextId);
        }
        if (!taskScopeEnabled()) {
            return WorkspaceRef.subtask(contextId);
        }
        // `SL-10` 审查者身份（核验/终报告审查循环带出的 reviewer 标志）→ 任务级只读句柄，
        // 静态检查在容器层以只读卷落底，与 EPHEMERAL_VERIFY 一次性路径的只读一致。
        boolean reviewer = ToolInvocationContext.currentReviewer();
        Long boundTaskId = ToolInvocationContext.currentTaskId();
        if (boundTaskId != null) {
            return taskRef(boundTaskId, contextId, reviewer);
        }
        SandboxScopes.Resolved resolved = scopes.resolve(contextId);
        return switch (resolved.kind()) {
            case TASK -> taskRef(resolved.id(), contextId, reviewer);
            case SCOPE -> WorkspaceRef.scope(resolved.id(), contextId);
        };
    }

    /**
     * 任务句柄：任务已绑定 workspace（`GT-14`）⇒ {@code workspace-{W}} 挂载；否则 {@code task-{T}}。
     *
     * <p><b>为什么不缓存 workspaceId 在这一层</b>：{@link TaskWorkspacePort} 自己带进程内缓存，
     * 失效锚是 bind / evict；此处再缓存一层只会多一个需要同步失效的副本。</p>
     */
    private WorkspaceRef taskRef(Long taskId, Long contextId, boolean reviewer) {
        Long workspaceId = workspaceIdOf(taskId);
        if (workspaceId != null) {
            return reviewer
                    ? WorkspaceRef.workspaceReadOnly(workspaceId, contextId)
                    : WorkspaceRef.workspace(workspaceId, contextId);
        }
        return reviewer
                ? WorkspaceRef.taskReadOnly(taskId, contextId)
                : WorkspaceRef.task(taskId, contextId);
    }

    /** {@code taskId → workspaceId}（无绑定 / 查询失败都按未绑定处理，回落旧布局）。 */
    private Long workspaceIdOf(Long taskId) {
        if (taskWorkspacePort == null || taskId == null) {
            return null;
        }
        try {
            return taskWorkspacePort.findWorkspaceIdByTaskId(taskId);
        } catch (RuntimeException e) {
            // 纯解析不得因一次查询失败把整条执行链打断：回落旧布局并留痕
            log.warn("解析任务 workspace 失败，按未绑定处理（回落 task-{T}）: taskId={}, err={}",
                    taskId, e.getMessage());
            return null;
        }
    }

    /** 任务级作用域是否启用（{@link OpenSandboxProperties#getScope()}；null 按缺省 task）。 */
    private boolean taskScopeEnabled() {
        String scope = properties.getScope();
        return scope == null || scope.isBlank() || "task".equalsIgnoreCase(scope.trim());
    }
}
