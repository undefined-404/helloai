package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.tool.ToolCallbackContributor;
import com.helloai.core.agent.tool.ToolContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.function.Predicate;

/**
 * {@code internal_git_status} / {@code internal_git_diff} 的「按条件可用」声明（`GT-3`）。
 *
 * <p><b>为什么需要</b>：{@link GitAuditTools} 是 {@code @Component} 而非
 * {@link ToolCallbackContributor} 的 {@code toolObject()} 载体（与
 * {@code SandboxExecutionToolContributor} 对 {@code InternalLlmExecutorTools} 的关系同构），
 * 其工具名的可见性由本类独立声明。</p>
 *
 * <p><b>摘除判据是两条 AND，不是一条</b>：</p>
 * <ol>
 *   <li>{@code helloai.git.enabled=false}（默认）⇒ 能力未启用；</li>
 *   <li>配了 {@code enabled} 但 <b>没有</b> {@code volume.workspace-root} ⇒ 仓库没有落盘位置。</li>
 * </ol>
 * <p>只判第一条会留下一个真实故障态：git 开着、工作区根没配，工具恒定返回「仓库未就位」。
 * 模型看到的是<b>一个存在但永远失败的工具</b>，无从判断是没配还是坏了——正是沙箱工具那条
 * 「不静默降级、直接摘除」的纪律要消除的形态。</p>
 *
 * <p><b>契约遵守</b>：纯函数（只读配置）、每 Turn 热路径廉价（两次 boolean / 空白判断）、
 * 与 {@link ToolContext} 无关（不依赖任何字段）⇒ 天然满足 fail-open 契约（不知道 ≠ 不具备）。</p>
 *
 * <p><b>判定委托能力所有者</b>：启用与否读 {@link GitProperties#isEnabled()}、工作区根读
 * {@link OpenSandboxProperties.Volume#getWorkspaceRoot()}——两者都是既有配置的<b>唯一事实源</b>，
 * 本类不重算、不缓存。</p>
 */
@Component
public class GitAuditToolContributor implements ToolCallbackContributor {

    private final GitProperties gitProperties;
    private final OpenSandboxProperties sandboxProperties;

    public GitAuditToolContributor(GitProperties gitProperties, OpenSandboxProperties sandboxProperties) {
        this.gitProperties = gitProperties;
        this.sandboxProperties = sandboxProperties;
    }

    /** 纯声明类 ⇒ {@code null}（工具本体在 {@link GitAuditTools}，由 {@code McpToolConfig} 单独承载）。 */
    @Override
    public Object toolObject() {
        return null;
    }

    @Override
    public Map<String, Predicate<ToolContext>> toolAvailability() {
        Predicate<ToolContext> usable = context -> gitProperties.isEnabled() && workspaceRootConfigured();
        return Map.of(
                GitAuditTools.TOOL_GIT_STATUS, usable,
                GitAuditTools.TOOL_GIT_DIFF, usable);
    }

    /**
     * 工作区根是否配置（空白即未配）。
     *
     * <p>空白与 null 一视同仁：{@code application.yml} 里该键的默认值是空字符串
     * （{@code ${SANDBOX_VOLUME_WORKSPACE_ROOT:}}），只判 null 会让「默认状态」被判成「已配置」。</p>
     */
    private boolean workspaceRootConfigured() {
        OpenSandboxProperties.Volume volume = sandboxProperties.getVolume();
        String root = volume == null ? null : volume.getWorkspaceRoot();
        return root != null && !root.isBlank();
    }
}
