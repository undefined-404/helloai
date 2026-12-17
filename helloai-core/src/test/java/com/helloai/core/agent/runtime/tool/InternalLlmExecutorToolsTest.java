package com.helloai.core.agent.runtime.tool;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxArtifact;
import com.helloai.core.agent.runtime.sandbox.SandboxCallOrigin;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import com.helloai.core.agent.runtime.sandbox.SkillInstallResult;
import com.helloai.core.agent.runtime.sandbox.impl.SkillExecutionSupport;
import com.helloai.core.agent.service.McpToolService;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.skill.AgentSkillSpecService;
import com.helloai.core.agent.skill.SkillPackage;
import com.helloai.core.agent.tool.ToolInvocationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link InternalLlmExecutorTools} 单测（REF-8.1 M1 / REF-8.3 M3）。
 *
 * <p>验证进程内 {@code @Tool} 的委托正确性：读型工具复用 {@link McpToolService}
 * 同名方法；交付登记 / 附件读取分别走 {@link AttachmentPort} 的 {{@code register}} / {code loadContent}；
 * 技能工具（REF-8.3）走 {@link AgentSkillSpecService} 的 {code listPackages} / {code loadBody}。
 * 均为进程内直连，无 {@code McpMcpServer} / {@code McpAuthContext} session 鉴权依赖。</p>
 */
@DisplayName("InternalLlmExecutorTools 进程内工具通道（REF-8.1 / REF-8.3）")
class InternalLlmExecutorToolsTest {

    private final McpToolService mcpToolService = mock(McpToolService.class);
    private final AttachmentPort attachmentPort = mock(AttachmentPort.class);
    private final AgentSkillSpecService agentSkillSpecService = mock(AgentSkillSpecService.class);
    private final com.helloai.core.agent.port.SubTaskCommandPort subTaskCommandPort =
            mock(com.helloai.core.agent.port.SubTaskCommandPort.class);
    private final SandboxExecutionService sandboxExecutionService = mock(SandboxExecutionService.class);
    private final com.helloai.core.agent.runtime.sandbox.impl.SkillExecutionSupport skillExecutionSupport =
            mock(com.helloai.core.agent.runtime.sandbox.impl.SkillExecutionSupport.class);
    private final com.helloai.core.agent.service.SkillArtifactExportService skillArtifactExportService =
            mock(com.helloai.core.agent.service.SkillArtifactExportService.class);
    private final ConversationService conversationService = mock(ConversationService.class);
    private final com.helloai.core.agent.runtime.sandbox.SandboxCallLedger sandboxCallLedger =
            new com.helloai.core.agent.runtime.sandbox.SandboxCallLedger();
    /** MA-5：internal_load_tool 惰性取注册表（ObjectProvider 构造期零解析，破内建循环依赖）。 */
    @SuppressWarnings("unchecked")
    private final ObjectProvider<com.helloai.core.agent.tool.ToolRegistry> toolRegistryProvider =
            mock(ObjectProvider.class);
    /** G-037：约束文档目录（internal_list_constraint_docs / internal_load_constraint_doc 白名单事实源）。 */
    private final com.helloai.core.shared.constraint.ConstraintDocCatalog constraintDocCatalog =
            mock(com.helloai.core.shared.constraint.ConstraintDocCatalog.class);
    /** G-051：输入附件注入所需的三件依赖（子任务快照 / 作用域解析 / 会话字节）。 */
    private final com.helloai.core.agent.port.SubTaskQueryPort subTaskQueryPort =
            mock(com.helloai.core.agent.port.SubTaskQueryPort.class);
    private final com.helloai.core.agent.port.ConversationMediaRefPort conversationMediaRefPort =
            mock(com.helloai.core.agent.port.ConversationMediaRefPort.class);
    private final com.helloai.core.agent.port.ChatAttachmentMediaPort chatAttachmentMediaPort =
            mock(com.helloai.core.agent.port.ChatAttachmentMediaPort.class);
    /** GT-3：仓库定位（约束文档 repoPath 通道用）；单测里默认解析为 null ⇒ 走平台通道。 */
    private final com.helloai.core.agent.runtime.git.GitWorkspaceLocator gitWorkspaceLocator =
            mock(com.helloai.core.agent.runtime.git.GitWorkspaceLocator.class);
    /** GT-4②：阶段提交通道；提交本体由 ExecutorCommitCoordinatorTest 覆盖。 */
    private final com.helloai.core.agent.runtime.git.ExecutorCommitCoordinator commitCoordinator =
            mock(com.helloai.core.agent.runtime.git.ExecutorCommitCoordinator.class);
    private final InternalLlmExecutorTools tools =
            new InternalLlmExecutorTools(mcpToolService, attachmentPort, agentSkillSpecService,
                    subTaskCommandPort, sandboxExecutionService, skillExecutionSupport,
                    skillArtifactExportService, conversationService, sandboxCallLedger,
                    toolRegistryProvider, constraintDocCatalog,
                    subTaskQueryPort, conversationMediaRefPort, chatAttachmentMediaPort,
                    gitWorkspaceLocator, commitCoordinator);

    /** REF-8.1 A1 强制闸门：本类工具仅可由内部执行链调用，单测需先绑定执行链上下文。 */
    @BeforeEach
    void bindInternalChain() {
        ToolInvocationContext.bind(11L, 22L);
    }

    @AfterEach
    void unbindInternalChain() {
        ToolInvocationContext.unbind();
    }

    @Test
    @DisplayName("REF-8.1 A1 闸门：未绑定执行链上下文时一律拒绝（外部越权不可达）")
    void shouldRejectWhenUnbound() {
        ToolInvocationContext.unbind();

        assertThatThrownBy(() -> tools.internalGetSubTaskDetail(11L, 22L))
                .isInstanceOf(BizException.class).hasMessageContaining("仅可由平台内部执行链调用");
        assertThatThrownBy(() -> tools.internalReadAttachment(11L, 50L))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> tools.internalAttachmentDigest(50L))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> tools.internalReadAttachmentRange(50L, 0L, null))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(tools::internalListSkills)
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> tools.internalRegisterOutputAttachment(
                11L, 22L, "x.md", "text/markdown", 1L, "minio://b/x.md"))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> tools.internalRunInSandbox(11L, 22L, "echo ok", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅可由平台内部执行链调用");
    }

    @Test
    @DisplayName("REF-8.1 A1 闸门：使用绑定的 agentId/subTaskId，忽略调用方传入值（不可越权冒充）")
    void shouldUseBoundIdsNotCallerSupplied() {
        McpToolService.SubTaskDetail detail = new McpToolService.SubTaskDetail();
        // 绑定值为 (11,22)；调用方冒充 (999,888) 也必须落到绑定值
        when(mcpToolService.getSubTaskDetailForInternal(11L, 22L)).thenReturn(detail);

        Object result = tools.internalGetSubTaskDetail(999L, 888L);

        assertThat(result).isSameAs(detail);
        verify(mcpToolService).getSubTaskDetailForInternal(11L, 22L);
    }

    @Test
    @DisplayName("internal_get_sub_task_detail：委托 McpToolService.getSubTaskDetailForInternal（进程内直连，含输入附件清单）")
    void shouldDelegateGetSubTaskDetail() {
        McpToolService.SubTaskDetail detail = new McpToolService.SubTaskDetail();
        detail.setSubTaskId(22L);
        detail.setTaskId(1L);
        detail.setTitle("t");
        // 依赖注入事例可空：这里只验证委托透传
        when(mcpToolService.getSubTaskDetailForInternal(11L, 22L)).thenReturn(detail);

        Object result = tools.internalGetSubTaskDetail(11L, 22L);

        assertThat(result).isSameAs(detail);
        verify(mcpToolService).getSubTaskDetailForInternal(11L, 22L);
    }

    @Test
    @DisplayName("internal_get_deps_summary：委托 McpToolService.getDepsSummary")
    void shouldDelegateGetDepsSummary() {
        McpToolService.GetDepsSummaryResult summary = new McpToolService.GetDepsSummaryResult();
        summary.setSubTaskId(22L);
        summary.setDepCount(1);
        summary.setReady(true);
        when(mcpToolService.getDepsSummary(11L, 22L)).thenReturn(summary);

        Object result = tools.internalGetDepsSummary(11L, 22L);

        assertThat(result).isSameAs(summary);
        verify(mcpToolService).getDepsSummary(11L, 22L);
    }

    @Test
    @DisplayName("internal_get_agent_status：委托 McpToolService.getAgentStatus")
    void shouldDelegateGetAgentStatus() {
        McpToolService.GetAgentStatusResult status = new McpToolService.GetAgentStatusResult();
        status.setAgentId(11L);
        status.setStatus("ACTIVE");
        when(mcpToolService.getAgentStatus(11L)).thenReturn(status);

        Object result = tools.internalGetAgentStatus(11L);

        assertThat(result).isSameAs(status);
        verify(mcpToolService).getAgentStatus(11L);
    }

    @Test
    @DisplayName("internal_register_output_attachment：走 AttachmentPort.register，不触发状态流转")
    void shouldRegisterOutputAttachment() {
        when(attachmentPort.register(11L, 22L, "out.md", "text/markdown", 10L, "minio://bucket/out.md"))
                .thenReturn(99L);

        Object result = tools.internalRegisterOutputAttachment(
                11L, 22L, "out.md", "text/markdown", 10L, "minio://bucket/out.md");

        assertThat(result).isEqualTo(Map.of("attachmentId", 99L, "subTaskId", 22L));
        verify(attachmentPort).register(11L, 22L, "out.md", "text/markdown", 10L, "minio://bucket/out.md");
    }

    @Test
    @DisplayName("internal_register_output_attachment：mimeType / fileSize 空时回退默认值")
    void shouldRegisterOutputAttachmentWithDefaults() {
        when(attachmentPort.register(11L, 22L, "out.bin",
                "application/octet-stream", 0L, "minio://bucket/a.bin")).thenReturn(5L);

        tools.internalRegisterOutputAttachment(11L, 22L, "out.bin", null, null, "minio://bucket/a.bin");

        verify(attachmentPort).register(11L, 22L, "out.bin",
                "application/octet-stream", 0L, "minio://bucket/a.bin");
    }

    @Test
    @DisplayName("internal_read_attachment：走 AttachmentPort.loadContent 并 UTF-8 解码")
    void shouldReadAttachment() {
        String content = "附件正文";
        when(attachmentPort.loadContent(50L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        Object result = tools.internalReadAttachment(11L, 50L);

        assertThat(result).isEqualTo(content);
        verify(attachmentPort).loadContent(50L);
    }

    @Test
    @DisplayName("internal_attachment_digest：chars 按码点、sha256 按 UTF-8 字节，只给头尾片段（总输出 ≤ 8192）")
    void shouldDigestAttachmentWithinBudget() {
        String content = "行".repeat(10_000);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        when(attachmentPort.loadContent(50L)).thenReturn(bytes);

        String result = (String) tools.internalAttachmentDigest(50L);

        assertThat(result).contains("[ATTACHMENT_DIGEST] id=50 chars=10000 bytes=" + bytes.length);
        assertThat(result).contains("sha256=");
        assertThat(result).contains("[HEAD]");
        assertThat(result).contains("[TAIL]");
        assertThat(result).startsWith("[ATTACHMENT_DIGEST]");
        assertThat(result.length()).isLessThanOrEqualTo(InternalLlmExecutorTools.RANGE_MAX_CHARS);
        verify(attachmentPort).loadContent(50L);
    }

    @Test
    @DisplayName("internal_attachment_digest：sha256 与已知摘要一致（算法口径不在工具里另造）")
    void digestSha256MatchesKnownVector() {
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        when(attachmentPort.loadContent(51L)).thenReturn(bytes);

        String result = (String) tools.internalAttachmentDigest(51L);

        assertThat(result).contains("sha256=ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("internal_read_attachment_range：缺省读 4096 码点，返回 next 供续读")
    void shouldReadAttachmentRangeWithDefaultLength() {
        String content = "x".repeat(10_000);
        when(attachmentPort.loadContent(52L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        String result = (String) tools.internalReadAttachmentRange(52L, 0L, null);

        assertThat(result).startsWith("[RANGE] id=52 chars=10000 offset=0 length=4096 next=4096");
        assertThat(result.length()).isLessThanOrEqualTo(InternalLlmExecutorTools.RANGE_MAX_CHARS);
    }

    @Test
    @DisplayName("internal_read_attachment_range：offset/length 精确切片，next=offset+实际长度")
    void shouldReadAttachmentRangeAtOffset() {
        String content = "0123456789".repeat(1_000);
        when(attachmentPort.loadContent(53L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        String result = (String) tools.internalReadAttachmentRange(53L, 5_000L, 1_000L);

        assertThat(result).startsWith("[RANGE] id=53 chars=10000 offset=5000 length=1000 next=6000");
        assertThat(result).contains(content.substring(5_000, 6_000));
    }

    @Test
    @DisplayName("internal_read_attachment_range：单次长度钳到 8192 上限以内")
    void shouldClampRangeLengthToUpperBound() {
        String content = "y".repeat(20_000);
        when(attachmentPort.loadContent(54L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        String result = (String) tools.internalReadAttachmentRange(54L, 0L, 50_000L);

        assertThat(result).contains(" length=" + (InternalLlmExecutorTools.RANGE_MAX_CHARS - 80));
        assertThat(result.length()).isLessThanOrEqualTo(InternalLlmExecutorTools.RANGE_MAX_CHARS);
    }

    @Test
    @DisplayName("internal_read_attachment_range：offset 越界 ⇒ 夹到文件尾，length=0、next=chars")
    void shouldClampOffsetToEnd() {
        String content = "z".repeat(100);
        when(attachmentPort.loadContent(55L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        String result = (String) tools.internalReadAttachmentRange(55L, 500L, 10L);

        assertThat(result).startsWith("[RANGE] id=55 chars=100 offset=100 length=0 next=100");
    }

    @Test
    @DisplayName("internal_read_attachment_range：offset / length 非法 ⇒ BizException（不静默夹值）")
    void shouldRejectInvalidRangeParams() {
        assertThatThrownBy(() -> tools.internalReadAttachmentRange(56L, -1L, 10L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("offset");
        assertThatThrownBy(() -> tools.internalReadAttachmentRange(56L, 0L, 0L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("length");
        assertThatThrownBy(() -> tools.internalReadAttachmentRange(56L, 0L, -5L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("length");
        verify(attachmentPort, never()).loadContent(56L);
    }


    void shouldListSkills() {
        SkillPackage pkg = new SkillPackage("eng-code-review", "1.0.0", "代码评审规范",
                List.of("search_knowledge"), List.of(), List.of(), Map.of(), Map.of(), List.of(), "eng-code-review.md");
        when(agentSkillSpecService.listPackages()).thenReturn(List.of(pkg));

        Object result = tools.internalListSkills();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) result;
        assertThat(list).hasSize(1);
        assertThat(list.get(0))
                .containsEntry("name", "eng-code-review")
                .containsEntry("version", "1.0.0")
                .containsEntry("requiredTools", List.of("search_knowledge"));
        verify(agentSkillSpecService).listPackages();
    }

    @Test
    @DisplayName("REF-8.3 internal_load_skill：惰性加载指定技能正文（走 AgentSkillSpecService.loadBody）")
    void shouldLoadSkillBody() {
        when(agentSkillSpecService.loadBody("eng-code-review")).thenReturn("## 代码评审规范\n正文……");

        Object result = tools.internalLoadSkill("eng-code-review");

        assertThat(result).isEqualTo("## 代码评审规范\n正文……");
        verify(agentSkillSpecService).loadBody("eng-code-review");
    }

    // ────────────────────────────────────────────────────────────
    //  G-037：internal_list/load_constraint_doc（约束文档目录 + 按需取）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("G-037 internal_list_constraint_docs：目录视图只含元数据（ref/title/summary/sections），不含正文")
    void shouldListConstraintDocs() {
        when(constraintDocCatalog.list()).thenReturn(List.of(
                new com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocEntry(
                        "code-style", "doc/HelloAI_CODE_STYLE.md", "HelloAI 代码开发规范", "代码契约……",
                        List.of(new com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocSectionMeta(
                                "s5", "Core 业务域结构", "^# 5\\. ")))));

        Object result = tools.internalListConstraintDocs();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) result;
        assertThat(list).hasSize(1);
        assertThat(list.get(0))
                .containsEntry("ref", "code-style")
                .containsEntry("title", "HelloAI 代码开发规范")
                .containsEntry("summary", "代码契约……");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) list.get(0).get("sections");
        assertThat(sections).hasSize(1);
        assertThat(sections.get(0)).containsEntry("id", "s5").containsEntry("title", "Core 业务域结构");
        verify(constraintDocCatalog).list();
    }

    @Test
    @DisplayName("G-037 internal_load_constraint_doc：按 ref+scope 读取章节正文（section 含 id/title/content）")
    void shouldLoadConstraintDoc() {
        // GT-3 起工具走三参重载（第三参 = 任务仓库根）；本用例未绑定 taskId ⇒ repoRoot 为 null
        when(constraintDocCatalog.load("code-style", List.of("s5", "s6"), null)).thenReturn(
                new com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocLoadResult(
                        "code-style", "HelloAI 代码开发规范",
                        List.of(new com.helloai.core.shared.constraint.ConstraintDocCatalog.LoadedSection(
                                "s5", "Core 业务域结构", "## 5. 正文……")),
                        false, null, "platform"));

        Object result = tools.internalLoadConstraintDoc("code-style", List.of("s5", "s6"));

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) result;
        assertThat(out)
                .containsEntry("ref", "code-style")
                .containsEntry("title", "HelloAI 代码开发规范")
                // 通道必须如实透出：读的是平台版还是仓库版，决定「按哪一版规范」这个结论
                .containsEntry("source", "platform");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) out.get("sections");
        assertThat(sections).hasSize(1);
        assertThat(sections.get(0))
                .containsEntry("id", "s5")
                .containsEntry("title", "Core 业务域结构")
                .containsEntry("content", "## 5. 正文……");
        verify(constraintDocCatalog).load("code-style", List.of("s5", "s6"), null);
    }

    @Test
    @DisplayName("GT-3 internal_load_constraint_doc：绑定 taskId 时按该任务仓库根定位（仓库通道优先）")
    void shouldResolveRepoRootFromBoundTaskId() {
        java.nio.file.Path repoRoot = java.nio.file.Path.of("/tmp/ws/task-99/repo");
        // 换绑：taskId=99（两参重载 taskId 恒为 null，这里必须用五参重载）
        ToolInvocationContext.bind(11L, 99L, 22L, 0);
        when(gitWorkspaceLocator.repoDir(99L)).thenReturn(repoRoot);
        when(constraintDocCatalog.load("code-style", List.of("s5"), repoRoot)).thenReturn(
                new com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocLoadResult(
                        "code-style", "HelloAI 代码开发规范",
                        List.of(new com.helloai.core.shared.constraint.ConstraintDocCatalog.LoadedSection(
                                "s5", "Core 业务域结构", "## 5. 正文……")),
                        false, null, "repo"));

        Object result = tools.internalLoadConstraintDoc("code-style", List.of("s5"));

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) result;
        assertThat(out).containsEntry("source", "repo");
        verify(gitWorkspaceLocator).repoDir(99L);
        verify(constraintDocCatalog).load("code-style", List.of("s5"), repoRoot);
    }

    @Test
    @DisplayName("G-037 internal_load_constraint_doc：不可用降级返 {ref, unavailable:true, reason}，不抛异常")
    void shouldReportUnavailableConstraintDoc() {
        when(constraintDocCatalog.load("evil", null, null)).thenReturn(
                com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocLoadResult
                        .unavailable("evil", "未登记的约束文档 ref: evil"));

        Object result = tools.internalLoadConstraintDoc("evil", null);

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) result;
        assertThat(out)
                .containsEntry("ref", "evil")
                .containsEntry("unavailable", true)
                .containsEntry("reason", "未登记的约束文档 ref: evil");
    }

    // ────────────────────────────────────────────────────────────
    //  MA-5：internal_load_tool（目录 + 按需取第一步）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("MA-5 internal_load_tool：resolve 命中返回完整描述，并写入 turn 内缓存（二次调用零重复解析）")
    void shouldLoadToolDescriptionAndCache() {
        com.helloai.core.agent.tool.ToolRegistry registry =
                mock(com.helloai.core.agent.tool.ToolRegistry.class);
        when(toolRegistryProvider.getIfAvailable()).thenReturn(registry);
        when(registry.resolve(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any(com.helloai.core.agent.tool.ToolContext.class)))
                .thenReturn(List.of(new com.helloai.core.agent.tool.ToolDefinition(
                        "internal_get_deps_summary", "【何时使用】确认前置依赖就绪情况…完整描述")));

        Object first = tools.internalLoadTool("internal_get_deps_summary");
        Object second = tools.internalLoadTool("internal_get_deps_summary");

        assertThat(first).isEqualTo("【何时使用】确认前置依赖就绪情况…完整描述");
        assertThat(second).isEqualTo(first);
        // turn 内缓存命中 ⇒ resolve 只被调一次（同轮重复加载不再解析）
        verify(registry, org.mockito.Mockito.times(1)).resolve(
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any(com.helloai.core.agent.tool.ToolContext.class));
    }

    @Test
    @DisplayName("MA-5 internal_load_tool：resolve 落空（不存在 / 条件摘除）→ 返回「不可用」提示，不写缓存")
    void shouldReportUnavailableTool() {
        com.helloai.core.agent.tool.ToolRegistry registry =
                mock(com.helloai.core.agent.tool.ToolRegistry.class);
        when(toolRegistryProvider.getIfAvailable()).thenReturn(registry);
        when(registry.resolve(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any(com.helloai.core.agent.tool.ToolContext.class)))
                .thenReturn(List.of());

        Object result = tools.internalLoadTool("internal_run_in_sandbox");

        assertThat(result).isInstanceOf(String.class).asString()
                .contains("不存在或当前不可用").contains("internal_run_in_sandbox");
        // 不可用不占缓存位 ⇒ 允许后续（环境恢复后）重试成功
        assertThat(ToolInvocationContext.cachedTool("internal_run_in_sandbox")).isNull();
    }

    @Test
    @DisplayName("MA-5 internal_load_tool：注册表降级（bean 缺失）→ 明确提示而非 NPE")
    void shouldHandleMissingRegistry() {
        when(toolRegistryProvider.getIfAvailable()).thenReturn(null);

        Object result = tools.internalLoadTool("internal_get_deps_summary");

        assertThat(result).isInstanceOf(String.class).asString().contains("暂不可用");
    }

    @Test
    @DisplayName("MA-5 internal_load_tool：空 / 空白工具名 → 拒绝")
    void shouldRejectBlankToolName() {
        assertThatThrownBy(() -> tools.internalLoadTool("  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("工具名不能为空");
        assertThatThrownBy(() -> tools.internalLoadTool(null))
                .isInstanceOf(BizException.class);
    }

    // ────────────────────────────────────────────────────────────
    //  REF-8.1.1：自报阻塞（「做不到」的结构化通道）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("REF-8.1.1 知情拒绝闸门：未读过任务详情即报阻塞 → 拒绝（不落任何状态）")
    void shouldRejectBlockedBeforeReadingDetail() {
        assertThatThrownBy(() -> tools.internalReportBlocked(11L, "缺少原始数据文件，无法核对字段"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须先调用 internal_get_sub_task_detail");
        verify(subTaskCommandPort, org.mockito.Mockito.never())
                .block(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("REF-8.1.1 原因过短（敷衍）→ 拒绝")
    void shouldRejectTooShortReason() {
        when(mcpToolService.getSubTaskDetailForInternal(11L, 22L)).thenReturn(new McpToolService.SubTaskDetail());
        tools.internalGetSubTaskDetail(11L, 22L);   // 满足知情闸门

        assertThatThrownBy(() -> tools.internalReportBlocked(11L, "做不了"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("阻塞原因过短");
    }

    @Test
    @DisplayName("REF-8.1.1 知情后报阻塞 → 子任务转 BLOCKED + 标记人工介入（不再进评审）")
    void shouldBlockSubTaskAfterReadingDetail() {
        when(mcpToolService.getSubTaskDetailForInternal(11L, 22L)).thenReturn(new McpToolService.SubTaskDetail());
        tools.internalGetSubTaskDetail(11L, 22L);

        Object result = tools.internalReportBlocked(11L, "缺少用户导出的原始数据文件，平台可读附件内无该文件，无法核对字段");

        verify(subTaskCommandPort).block(22L,
                "缺少用户导出的原始数据文件，平台可读附件内无该文件，无法核对字段", 11L);
        verify(subTaskCommandPort).markManualIntervention(
                org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq("executor_reported_blocked"),
                org.mockito.ArgumentMatchers.anyMap());
        // LOG-20261112：自报阻塞补对话结论，避免执行轮只挂请求行悬空。
        verify(conversationService).addMessage(
                org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq(11L),
                org.mockito.ArgumentMatchers.eq("assistant"),
                org.mockito.ArgumentMatchers.eq("agent"),
                org.mockito.ArgumentMatchers.contains("执行阻塞"),
                org.mockito.ArgumentMatchers.eq("sub_task_execute_blocked"));
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) result;
        assertThat(map).containsEntry("status", "BLOCKED").containsEntry("subTaskId", 22L);
    }

    @Test
    @DisplayName("REF-8.1.1 闸门随执行链：解绑后调用记录清零（不跨链串味）")
    void shouldClearCalledMarkersOnUnbind() {
        when(mcpToolService.getSubTaskDetailForInternal(11L, 22L)).thenReturn(new McpToolService.SubTaskDetail());
        tools.internalGetSubTaskDetail(11L, 22L);
        assertThat(ToolInvocationContext.hasCalled("internal_get_sub_task_detail")).isTrue();

        ToolInvocationContext.unbind();
        assertThat(ToolInvocationContext.hasCalled("internal_get_sub_task_detail")).isFalse();
        ToolInvocationContext.bind(11L, 22L);   // 复位供 @AfterEach/#后续用例
    }

    // ────────────────────────────────────────────────────────────
    //  S-8：沙箱执行通道（internal_run_in_sandbox）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("S-8 internal_run_in_sandbox：绑定执行链下委托 SandboxExecutionService.execute（用绑定 subTaskId）")
    void shouldRunInSandboxWithBoundSubTaskId() {
        ExecuteResponse response = new ExecuteResponse("out", 0, false);
        when(sandboxExecutionService.execute(22L, null, "python -c 'print(1)'", 30,
                SandboxCallOrigin.EXECUTOR, 0)).thenReturn(response);

        Object result = tools.internalRunInSandbox(999L, 888L, "python -c 'print(1)'", 30);

        // 调用方冒充 (999,888) 也必须落到绑定值 (11,22) → subTaskId=22
        assertThat(result).isSameAs(response);
        verify(sandboxExecutionService).execute(22L, null, "python -c 'print(1)'", 30,
                SandboxCallOrigin.EXECUTOR, 0);
    }

    @Test
    @DisplayName("S-8 internal_run_in_sandbox：timeoutSeconds 为空时透传 null（由执行服务按默认 30 处理）")
    void shouldPassNullTimeoutToExecutionService() {
        when(sandboxExecutionService.execute(22L, null, "echo ok", null,
                SandboxCallOrigin.EXECUTOR, 0))
                .thenReturn(new ExecuteResponse("ok", 0, false));

        tools.internalRunInSandbox(11L, 22L, "echo ok", null);

        verify(sandboxExecutionService).execute(22L, null, "echo ok", null,
                SandboxCallOrigin.EXECUTOR, 0);
    }

    @Test
    @DisplayName("内部执行规格：executorSpec=java ⇒ 按规格名执行，未给超时时默认 1800")
    void shouldUseExplicitExecutorSpecAndLongDefaultTimeout() {
        when(subTaskQueryPort.findById(22L)).thenReturn(SubTaskSnapshot.builder()
                .id(22L).taskId(33L)
                .context(Map.of(SubTaskContextKeys.EXECUTOR_SPEC, "java"))
                .build());
        ExecuteResponse response = new ExecuteResponse("maven ok", 0, false);
        when(sandboxExecutionService.executeWithSpecName(22L, "java", "mvn -v", 1800,
                SandboxCallOrigin.EXECUTOR, 0)).thenReturn(response);

        Object result = tools.internalRunInSandbox(11L, 22L, "mvn -v", null);

        assertThat(result).isSameAs(response);
        verify(sandboxExecutionService).executeWithSpecName(22L, "java", "mvn -v", 1800,
                SandboxCallOrigin.EXECUTOR, 0);
    }

    @Test
    @DisplayName("内部执行规格：无 executorSpec 时从 acceptanceCommand.spec 兼容回落")
    void shouldFallbackToAcceptanceSpecForExecutor() {
        when(subTaskQueryPort.findById(22L)).thenReturn(SubTaskSnapshot.builder()
                .id(22L).taskId(33L)
                .context(Map.of(SubTaskContextKeys.ACCEPTANCE_COMMAND, Map.of(
                        "cmd", "mvn test", "spec", "java", "timeoutSeconds", 1800)))
                .build());
        ExecuteResponse response = new ExecuteResponse("maven ok", 0, false);
        when(sandboxExecutionService.executeWithSpecName(22L, "java", "mvn test", 600,
                SandboxCallOrigin.EXECUTOR, 0)).thenReturn(response);

        Object result = tools.internalRunInSandbox(11L, 22L, "mvn test", 600);

        assertThat(result).isSameAs(response);
        verify(sandboxExecutionService).executeWithSpecName(22L, "java", "mvn test", 600,
                SandboxCallOrigin.EXECUTOR, 0);
    }

    @Test
    @DisplayName("内部执行工具：沙箱内 git 调用在入口被拒（含 /usr/bin/git），不调用沙箱通道")
    void shouldBlockGitInvocationInsideSandbox() {
        Object plain = tools.internalRunInSandbox(11L, 22L, "git status", 30);
        Object pathQualified = tools.internalRunInSandbox(11L, 22L, "/usr/bin/git push origin HEAD", 30);

        assertThat(plain).isInstanceOf(ExecuteResponse.class);
        assertThat(((ExecuteResponse) plain).output()).contains("禁止").contains("git");
        assertThat(((ExecuteResponse) pathQualified).output()).contains("禁止");
        verifyNoInteractions(sandboxExecutionService);
    }

    @Test
    @DisplayName("reviewer 不继承 executorSpec：仍走默认规格，避免只读槽误用写型 Java 规格")
    void reviewerShouldNotUseExecutorSpec() {
        ToolInvocationContext.bind(11L, 33L, 22L, 2, true);
        when(sandboxExecutionService.execute(22L, null, "echo ok", 30,
                SandboxCallOrigin.REVIEWER, 2))
                .thenReturn(new ExecuteResponse("ok", 0, false));

        tools.internalRunInSandbox(11L, 22L, "echo ok", 30);

        verify(sandboxExecutionService).execute(22L, null, "echo ok", 30,
                SandboxCallOrigin.REVIEWER, 2);
        verifyNoInteractions(subTaskQueryPort);
    }

    @Test
    @DisplayName("S-8 internal_run_in_sandbox：执行失败/超时也结构化返回（不抛异常，交给模型判定）")
    void shouldReturnStructuredFailureFromSandbox() {
        ExecuteResponse failed = new ExecuteResponse("sandbox execution failed: ConnectException: x",
                ExecuteResponse.EXIT_CODE_ERROR, false);
        when(sandboxExecutionService.execute(22L, null, "cat nope.txt", 30,
                SandboxCallOrigin.EXECUTOR, 0)).thenReturn(failed);

        Object result = tools.internalRunInSandbox(11L, 22L, "cat nope.txt", 30);

        assertThat(result).isSameAs(failed);
        verify(sandboxExecutionService).execute(22L, null, "cat nope.txt", 30,
                SandboxCallOrigin.EXECUTOR, 0);
    }
    // ────────────────────────────────────────────────────────────
    //  SL-5：台账查询（internal_list_sandbox_calls）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("SL-5 internal_list_sandbox_calls：只返回绑定子任务的条目，含 callId / origin / round")
    @SuppressWarnings("unchecked")
    void shouldListSandboxCallsOfBoundSubTask() {
        sandboxCallLedger.record(22L, "pwd", new ExecuteResponse("ok", 0, false),
                SandboxCallOrigin.EXECUTOR, 2);
        sandboxCallLedger.record(22L, "pytest", new ExecuteResponse("fail", 1, false),
                SandboxCallOrigin.EXECUTOR, 3);
        sandboxCallLedger.record(99L, "other", new ExecuteResponse("x", 0, false),
                SandboxCallOrigin.EXECUTOR, 1);

        Map<String, Object> result = (Map<String, Object>) tools.internalListSandboxCalls(999L, 888L, null);

        assertThat(result.get("count")).isEqualTo(2);
        List<Map<String, Object>> calls = (List<Map<String, Object>>) result.get("calls");
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0).get("command")).isEqualTo("pwd");
        assertThat(calls.get(0).get("callId")).isNotNull();
        assertThat(calls.get(0).get("origin")).isEqualTo("executor");
        assertThat(calls.get(0).get("round")).isEqualTo(2);
        assertThat(calls.get(1).get("exitCode")).isEqualTo(1);
    }

    @Test
    @DisplayName("SL-5 internal_list_sandbox_calls：limit 缺省 20、钳制到 1~50，取最近 N 条（升序）")
    @SuppressWarnings("unchecked")
    void shouldClampLimitAndTakeTail() {
        for (int i = 0; i < 3; i++) {
            sandboxCallLedger.record(22L, "cmd-" + i, new ExecuteResponse("ok", 0, false),
                    SandboxCallOrigin.EXECUTOR, 1);
        }

        Map<String, Object> one = (Map<String, Object>) tools.internalListSandboxCalls(null, null, 1);
        assertThat(one.get("count")).isEqualTo(1);
        assertThat(((List<Map<String, Object>>) one.get("calls")).get(0).get("command"))
                .isEqualTo("cmd-2");

        Map<String, Object> zero = (Map<String, Object>) tools.internalListSandboxCalls(null, null, 0);
        assertThat(zero.get("count")).isEqualTo(1);

        Map<String, Object> many = (Map<String, Object>) tools.internalListSandboxCalls(null, null, 999);
        assertThat(many.get("count")).isEqualTo(3);
    }

    @Test
    @DisplayName("SL-5 internal_list_sandbox_calls：未绑定执行链上下文 ⇒ 拒绝")
    void shouldRejectListSandboxCallsWithoutChain() {
        ToolInvocationContext.unbind();

        assertThatThrownBy(() -> tools.internalListSandboxCalls(11L, 22L, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅可由平台内部执行链调用");
    }

    // ===== SKX-8：internal_run_skill / internal_read_artifact（2026-10-26） =====

    private static SkillExecutionSupport.SkillTarget archifyTarget() {
        return new SkillExecutionSupport.SkillTarget("archify", "3.1.0", null);
    }

    @Test
    @DisplayName("SKX-8 internal_run_skill：未绑定执行链上下文 ⇒ 拒绝（与其它 internal 工具同闸门）")
    void runSkillShouldRejectWithoutChain() {
        ToolInvocationContext.unbind();

        assertThatThrownBy(() -> tools.internalRunSkill(11L, 22L, "archify",
                "node bin/archify.mjs --help", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("内部执行链");
        verifyNoInteractions(skillExecutionSupport);
    }

    @Test
    @DisplayName("SKX-8 internal_run_skill：技能未入库 ⇒ 拒绝并列出可用包（不静默回落）")
    void runSkillShouldRejectUnknownSkill() {
        when(skillExecutionSupport.resolve("nope")).thenReturn(null);
        when(skillExecutionSupport.availableSkillNames()).thenReturn(List.of("archify"));

        assertThatThrownBy(() -> tools.internalRunSkill(11L, 22L, "nope", "ls", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("技能未入库")
                .hasMessageContaining("archify");
        verify(sandboxExecutionService, never()).installSkillPackage(any(), any(), any(), any());
    }

    @Test
    @DisplayName("SKX-8 internal_run_skill：注入失败 ⇒ 拒绝执行命令（不跑半装包）")
    void runSkillShouldFailWhenInstallFails() {
        when(skillExecutionSupport.resolve("archify")).thenReturn(archifyTarget());
        when(skillExecutionSupport.ensureInstalled(22L, archifyTarget()))
                .thenReturn(SkillInstallResult.fail("技能包加载失败: 清单与实际内容不一致"));

        assertThatThrownBy(() -> tools.internalRunSkill(11L, 22L, "archify", "node bin/archify.mjs --help", 30))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("注入失败")
                .hasMessageContaining("清单与实际内容不一致");
        verify(skillExecutionSupport, never()).run(any(), any(), any(), any());
    }

    @Test
    @DisplayName("SKX-8 internal_run_skill：正常路径 ⇒ 返回 skill / skillDir / installed / 执行结果")
    void runSkillShouldReturnStructuredResult() {
        when(skillExecutionSupport.resolve("archify")).thenReturn(archifyTarget());
        when(skillExecutionSupport.ensureInstalled(22L, archifyTarget()))
                .thenReturn(SkillInstallResult.ok(122, 4_330_504L, "/workspace/skills/archify", true, "skipped"));
        // MA-3：执行身份必须显式传下去（agentId / taskId 此前在这里被丢弃）
        when(skillExecutionSupport.run(any(SkillExecutionSupport.SkillRunContext.class),
                eq(archifyTarget()), eq("node bin/archify.mjs doctor"), eq(60)))
                .thenReturn(new ExecuteResponse("Archify is ready.", 0, false));

        Object result = tools.internalRunSkill(11L, 22L, "archify", "node bin/archify.mjs doctor", 60);

        assertThat(result).isInstanceOf(Map.class);
        Map<?, ?> map = (Map<?, ?>) result;
        assertThat(map.get("skill")).isEqualTo("archify@3.1.0");
        assertThat(map.get("skillDir")).isEqualTo("/workspace/skills/archify");
        assertThat(map.get("exitCode")).isEqualTo(0);
        assertThat(map.get("output")).isEqualTo("Archify is ready.");
        assertThat(map.get("installed")).isEqualTo(Map.of("files", 122, "bytes", 4_330_504L, "skipped", true));
        // 绑定值为 (11,22)：agentId=11 / subTaskId=22 / round=0 / taskId 未绑定 ⇒ null
        org.mockito.ArgumentCaptor<SkillExecutionSupport.SkillRunContext> ctxCaptor =
                org.mockito.ArgumentCaptor.forClass(SkillExecutionSupport.SkillRunContext.class);
        verify(skillExecutionSupport).run(ctxCaptor.capture(), eq(archifyTarget()),
                eq("node bin/archify.mjs doctor"), eq(60));
        SkillExecutionSupport.SkillRunContext ctx = ctxCaptor.getValue();
        assertThat(ctx.agentId()).isEqualTo(11L);
        assertThat(ctx.subTaskId()).isEqualTo(22L);
        assertThat(ctx.scopeId()).isEqualTo(22L);
        assertThat(ctx.round()).isZero();
    }

    @Test
    @DisplayName("SKX-8 internal_read_artifact：产物不存在 ⇒ 拒绝（提示路径与沙箱重建）")
    void readArtifactShouldRejectWhenMissing() {
        when(sandboxExecutionService.readArtifact(22L, "/workspace/out/x.html", 0)).thenReturn(null);

        assertThatThrownBy(() -> tools.internalReadArtifact(11L, 22L, "/workspace/out/x.html", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("产物不存在");
    }

    @Test
    @DisplayName("SKX-8 / SL-3 internal_read_artifact：小产物全文内联；超限内联前 8000 字符并标 truncated")
    void readArtifactShouldInlineOnlySmallContent() {
        when(sandboxExecutionService.readArtifact(22L, "/workspace/out/small.json", 0))
                .thenReturn(new SandboxArtifact("/workspace/out/small.json",
                        "{\"ok\":true}".getBytes(StandardCharsets.UTF_8),
                        "application/json", "a".repeat(64), false));
        when(sandboxExecutionService.readArtifact(22L, "/workspace/out/big.html", 0))
                .thenReturn(new SandboxArtifact("/workspace/out/big.html",
                        new byte[20_000], "text/html", "b".repeat(64), false));

        Map<?, ?> small = (Map<?, ?>) tools.internalReadArtifact(11L, 22L, "/workspace/out/small.json", null);
        Map<?, ?> big = (Map<?, ?>) tools.internalReadArtifact(11L, 22L, "/workspace/out/big.html", null);

        assertThat(small.get("content")).isEqualTo("{\"ok\":true}");
        assertThat(small.get("sha256")).isEqualTo("a".repeat(64));
        assertThat(small.get("truncated")).isEqualTo(false);
        // SL-3：按字符（不是字节）截断后仍内联开头，不再只丢一句「未内联」
        assertThat((String) big.get("content")).hasSize(8_000);
        assertThat(big.get("truncated")).isEqualTo(true);
        assertThat(big.containsKey("note")).isFalse();
        assertThat(big.get("size")).isEqualTo(20_000);
    }

    // ===== SL-3（2026-11-13）：内联长度按字符计（中文不再被字节数误伤） =====

    @Test
    @DisplayName("SL-3 内联：3000 汉字（UTF-8 9000 字节）全文内联；未超 8000 字符不截断")
    void inlineShouldCountCharactersNotBytes() {
        String chinese = "测".repeat(3_000);

        assertThat(chinese.getBytes(StandardCharsets.UTF_8)).hasSize(9_000);
        assertThat(InternalLlmExecutorTools.inlineArtifactText(chinese)).isEqualTo(chinese);
    }

    @Test
    @DisplayName("SL-3 内联：ASCII 边界 8000 字符不截、8001 字符截到 8000")
    void inlineShouldRespectCharacterBoundary() {
        String atLimit = "a".repeat(8_000);
        String overLimit = "a".repeat(8_001);

        assertThat(InternalLlmExecutorTools.inlineArtifactText(atLimit)).isEqualTo(atLimit);
        assertThat(InternalLlmExecutorTools.inlineArtifactText(overLimit)).hasSize(8_000);
        assertThat(InternalLlmExecutorTools.inlineArtifactText(null)).isEmpty();
    }

    @Test
    @DisplayName("SL-3 内联：截断点落在代理对中间时退一格（不产出半个码点）")
    void inlineShouldNotSplitSurrogatePair() {
        String emoji = "😀";           // U+1F600，占两个 char
        String text = "a".repeat(7_999) + emoji + "b";

        String truncated = InternalLlmExecutorTools.inlineArtifactText(text);

        assertThat(truncated).hasSize(7_999);
        assertThat(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1))).isFalse();
    }

    // ===== SKX-11：internal_export_artifact（沙箱字节 → 对象存储 → 附件登记，2026-10-26） =====

    @Test
    @DisplayName("SKX-11 internal_export_artifact：未绑定执行链上下文 ⇒ 拒绝（与其它 internal 工具同闸门）")
    void exportArtifactShouldRejectWithoutChain() {
        ToolInvocationContext.unbind();

        assertThatThrownBy(() -> tools.internalExportArtifact(11L, 22L, "/workspace/out/g.html", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("内部执行链");
        verifyNoInteractions(skillArtifactExportService);
    }

    @Test
    @DisplayName("SKX-11 internal_export_artifact：正常路径 ⇒ 回 attachmentId / fileName / size / sha256")
    void exportArtifactShouldReturnAttachmentIdentity() {
        when(skillArtifactExportService.export(11L, 22L, "/workspace/out/g.html", "arch-graph.html"))
                .thenReturn(new com.helloai.core.agent.service.SkillArtifactExportService.ExportResult(
                        9001L, "arch-graph.html", "text/html", 819_076L, "c".repeat(64)));

        Map<?, ?> result = (Map<?, ?>) tools.internalExportArtifact(
                11L, 22L, "/workspace/out/g.html", "arch-graph.html");

        assertThat(result.get("attachmentId")).isEqualTo(9001L);
        assertThat(result.get("fileName")).isEqualTo("arch-graph.html");
        assertThat(result.get("mime")).isEqualTo("text/html");
        assertThat(result.get("size")).isEqualTo(819_076L);
        assertThat(result.get("sha256")).isEqualTo("c".repeat(64));
        assertThat(result.get("note").toString()).contains("附件");
        // 不外露 storageUrl：模型拿它没用，而内部存储地址属于不该扩散的实现细节
        assertThat(result.containsKey("storageUrl")).isFalse();
    }

    @Test
    @DisplayName("SKX-11 internal_export_artifact：超上限 / 产物不存在 ⇒ 拒绝原因原样透传（不吞成成功）")
    void exportArtifactShouldPropagateRejections() {
        when(skillArtifactExportService.export(11L, 22L, "/workspace/out/huge.html", null))
                .thenThrow(new BizException("产物超过单文件上限（5242880 字节），拒绝导出以免交付被截断的文件"));

        assertThatThrownBy(() -> tools.internalExportArtifact(11L, 22L, "/workspace/out/huge.html", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("单文件上限");
    }

    // ── RV-14 internal_stage_attachment_to_sandbox ─────────────────────────

    /**
     * 绑定 (11,22) 的子任务快照：taskId=33。
     *
     * <p>`G-034` 起 stage-in 的产物件白名单是<b>任务级</b>的，而
     * {@link com.helloai.core.agent.tool.ToolInvocationContext#bind(Long, Long)}（两参重载）
     * 不带 taskId ⇒ 走 {@code subTaskQueryPort.findById} 回退。故所有 stage 用例都要么
     * stub 本方法、要么用带 taskId 的重载绑定。</p>
     */
    private com.helloai.core.agent.port.SubTaskSnapshot taskScopeSnapshot() {
        return com.helloai.core.agent.port.SubTaskSnapshot.builder()
                .id(22L)
                .status(com.helloai.common.constant.SubTaskStatus.IN_PROGRESS)
                .taskId(33L)
                .build();
    }

    @Test
    @DisplayName("RV-14 stage-in：注入成功返回路径/size/sha256（与 digest 同源算法），写入绑定子任务的沙箱")
    @SuppressWarnings("unchecked")
    void stageAttachmentShouldWriteToSandbox() {
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(50L, "data.csv", "csv", "text/csv",
                        (long) bytes.length, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));
        when(attachmentPort.loadContent(50L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(eq(22L), eq("/tmp/staged/50-data.csv"), eq(bytes)))
                .thenReturn(true);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(11L, 22L, 50L, null);

        assertThat(result.get("staged")).isEqualTo(true);
        assertThat(result.get("path")).isEqualTo("/tmp/staged/50-data.csv");
        assertThat(result.get("size")).isEqualTo(bytes.length);
        // 与 internal_attachment_digest 同一 sha256 向量 ⇒ 对账口径一致
        assertThat(result.get("sha256"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(result.get("fileName")).isEqualTo("data.csv");
        assertThat(result.get("note").toString()).contains("internal_run_in_sandbox");
        // 自己的产物不回 sourceSubTaskId：回了只会让模型以为清单里多了一行
        assertThat(result.containsKey("sourceSubTaskId")).isFalse();
        verify(sandboxExecutionService).writeArtifact(22L, "/tmp/staged/50-data.csv", bytes);
    }

    @Test
    @DisplayName("G-034 stage-in(artifact)：注入上游同任务产物成功，回带 sourceSubTaskId 标明归属")
    @SuppressWarnings("unchecked")
    void stageAttachmentShouldInjectUpstreamArtifactOfSameTask() {
        byte[] bytes = "upstream".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        // 附件 60 属于同任务的另一个子任务 44 —— 这正是「拿上游产物交叉验证」要走的路径
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(60L, "sales_2024.csv", "csv", "text/csv",
                        (long) bytes.length, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 44L)));
        when(attachmentPort.loadContent(60L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(eq(22L), eq("/tmp/staged/60-sales_2024.csv"), eq(bytes)))
                .thenReturn(true);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(11L, 22L, 60L, null);

        assertThat(result.get("staged")).isEqualTo(true);
        assertThat(result.get("path")).isEqualTo("/tmp/staged/60-sales_2024.csv");
        assertThat(result.get("origin")).isEqualTo("artifact");
        assertThat(result.get("sourceSubTaskId")).isEqualTo(44L);
        // 白名单按任务查，不再按子任务查
        verify(attachmentPort, never()).listActive(any());
    }

    @Test
    @DisplayName("RV-14 stage-in：越权 id（不在本任务有效附件内）⇒ 拒绝，不读内容不写沙箱")
    void stageAttachmentShouldRejectForeignId() {
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(51L, "a.md", "md", "text/markdown",
                        3L, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 999L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("拒绝注入");
        verify(attachmentPort, never()).loadContent(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-034 stage-in：跨任务 id ⇒ 拒绝（任务级白名单只管本任务，不跨任务）")
    void stageAttachmentShouldRejectCrossTaskId() {
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        // 本任务 33 内只有 51；61 属于别的任务，故查不到 ⇒ 必须拒绝
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(51L, "a.md", "md", "text/markdown",
                        3L, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 61L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不再属于本任务的有效产物")
                // 真机（19:35:32）暴露：驳回会把旧轮产物整体置 INACTIVE，模型只看到「不属于本任务」
                // 会误判成 id 抄错而反复试错。报错必须点出「驳回失效」这条最常见原因。
                .hasMessageContaining("驳回后旧轮产物已整体失效")
                .hasMessageContaining("deps[].attachments");
        verify(attachmentPort, never()).loadContent(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-034 stage-in：归属任务无法确定 ⇒ 拒绝（绝不退化成空条件放行）")
    void stageAttachmentShouldRejectWhenTaskScopeUnknown() {
        // 未绑定 taskId 且快照查不到 ⇒ resolveTaskIdForAttachmentScope 抛错，不得当成「全库可注入」
        when(subTaskQueryPort.findById(22L)).thenReturn(null);

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 50L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无法确定当前子任务的所属任务");
        verify(attachmentPort, never()).listActiveByTask(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-034 stage-in：执行链已绑定 taskId 时直接用它，不再二次查库")
    @SuppressWarnings("unchecked")
    void stageAttachmentShouldPreferBoundTaskId() {
        try {
            ToolInvocationContext.bind(11L, 33L, 22L, 0);   // SL-8：执行链本就绑定 taskId
            byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
            when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                    new com.helloai.core.agent.port.AttachmentRef(62L, "b.txt", "txt", "text/plain",
                            1L, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));
            when(attachmentPort.loadContent(62L)).thenReturn(bytes);
            when(sandboxExecutionService.writeArtifact(any(), any(), any())).thenReturn(true);

            Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(
                    11L, 22L, 62L, null);

            assertThat(result.get("staged")).isEqualTo(true);
            verify(subTaskQueryPort, never()).findById(any());
        } finally {
            ToolInvocationContext.bind(11L, 22L);
        }
    }

    @Test
    @DisplayName("RV-14 stage-in：平台不可直读附件 ⇒ 拒绝（contentLoadable=false）")
    void stageAttachmentShouldRejectUnloadable() {
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(52L, "ext.csv", "csv", "text/csv",
                        10L, com.helloai.common.constant.AttachmentStatus.ACTIVE, false, 22L)));

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 52L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不可直读");
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("RV-14 stage-in：沙箱写入失败 ⇒ staged=false 降级指引，不抛异常")
    @SuppressWarnings("unchecked")
    void stageAttachmentShouldDegradeOnWriteFailure() {
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(53L, "s.sh", "sh", "text/x-sh",
                        1L, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));
        when(attachmentPort.loadContent(53L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(any(), any(), any())).thenReturn(false);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(11L, 22L, 53L, null);

        assertThat(result.get("staged")).isEqualTo(false);
        assertThat(result.get("path")).isNull();
        assertThat(result.get("note").toString()).contains("internal_read_attachment_range");
    }

    @Test
    @DisplayName("RV-14 stage-in：文件名消毒——路径分隔与父目录引用被剥离")
    @SuppressWarnings("unchecked")
    void stageAttachmentShouldSanitizeFileName() {
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(taskScopeSnapshot());
        when(attachmentPort.listActiveByTask(33L)).thenReturn(List.of(
                new com.helloai.core.agent.port.AttachmentRef(54L, "../../etc/passwd", "txt", "text/plain",
                        1L, com.helloai.common.constant.AttachmentStatus.ACTIVE, true, 22L)));
        when(attachmentPort.loadContent(54L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(any(), any(), any())).thenReturn(true);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(11L, 22L, 54L, null);

        String path = (String) result.get("path");
        assertThat(path).startsWith("/tmp/staged/54-");
        assertThat(path).doesNotContain("..");
        assertThat(path).doesNotContain("/etc/");
        assertThat(path).isEqualTo("/tmp/staged/54-passwd");
    }

    // ── G-051 internal_stage_attachment_to_sandbox(origin=input) ────────────

    /** 造一个绑定 (11,22) 的子任务快照：taskId=33，context 原样传给端口。 */
    private com.helloai.core.agent.port.SubTaskSnapshot inputScopeSnapshot() {
        return new com.helloai.core.agent.port.SubTaskSnapshot(
                22L, com.helloai.common.constant.SubTaskStatus.IN_PROGRESS, 33L, 11L,
                java.util.Map.<String, Object>of("mediaRefIds", java.util.List.of(70L)), "取主色", "c", "d", "a",
                "cn", "HIGH", 0, null, 0, 0, 1, java.util.List.of(), java.util.List.of());
    }

    @Test
    @DisplayName("G-051 stage-in(origin=input)：作用域内输入件注入成功，路径带 input- 前缀（不与产物件撞号）")
    @SuppressWarnings("unchecked")
    void stageInputAttachmentShouldInjectScopedInput() {
        byte[] bytes = "png-bytes".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(inputScopeSnapshot());
        when(conversationMediaRefPort.listScopedInputAttachments(eq(33L), eq(22L), any()))
                .thenReturn(List.of(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                        70L, "vu-red-64.png", "image/png", (long) bytes.length)));
        when(chatAttachmentMediaPort.loadChatAttachmentContent(70L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(eq(22L), eq("/tmp/staged/input-70-vu-red-64.png"), eq(bytes)))
                .thenReturn(true);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(
                11L, 22L, 70L, "input");

        assertThat(result.get("staged")).isEqualTo(true);
        assertThat(result.get("path")).isEqualTo("/tmp/staged/input-70-vu-red-64.png");
        assertThat(result.get("origin")).isEqualTo("input");
        assertThat(result.get("fileName")).isEqualTo("vu-red-64.png");
        // 产物表通道完全没被触碰：两表主键空间独立，混用即静默注入错文件
        verify(attachmentPort, never()).listActive(any());
        verify(attachmentPort, never()).loadContent(any());
    }

    @Test
    @DisplayName("G-051 stage-in(origin=input)：作用域外 id ⇒ 拒绝，不读字节不写沙箱")
    void stageInputAttachmentShouldRejectOutOfScope() {
        when(subTaskQueryPort.findById(22L)).thenReturn(inputScopeSnapshot());
        // 作用域里只有 70；传 71 必须被拒（不回落成「整个会话」）
        when(conversationMediaRefPort.listScopedInputAttachments(eq(33L), eq(22L), any()))
                .thenReturn(List.of(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                        70L, "vu-red-64.png", "image/png", 10L)));

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 71L, "input"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("输入附件作用域")
                .hasMessageContaining("inputAttachments");
        verify(chatAttachmentMediaPort, never()).loadChatAttachmentContent(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-051 stage-in(origin=input)：未声明作用域（空清单）⇒ 拒绝，不读字节")
    void stageInputAttachmentShouldRejectWhenScopeEmpty() {
        when(subTaskQueryPort.findById(22L)).thenReturn(inputScopeSnapshot());
        when(conversationMediaRefPort.listScopedInputAttachments(eq(33L), eq(22L), any()))
                .thenReturn(List.of());

        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 70L, "input"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("拒绝注入");
        verify(chatAttachmentMediaPort, never()).loadChatAttachmentContent(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-051 stage-in：origin 取值非法 ⇒ 明确报错（不静默按 artifact 处理）")
    void stageAttachmentShouldRejectUnknownOrigin() {
        assertThatThrownBy(() -> tools.internalStageAttachmentToSandbox(11L, 22L, 70L, "inputs"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("origin 取值非法")
                .hasMessageContaining("artifact")
                .hasMessageContaining("input");
        verify(attachmentPort, never()).listActive(any());
        verify(sandboxExecutionService, never()).writeArtifact(any(), any(), any());
    }

    @Test
    @DisplayName("G-051 stage-in：origin 大小写/空白容错（\" INPUT \" 等价 input）")
    @SuppressWarnings("unchecked")
    void stageInputAttachmentShouldNormalizeOrigin() {
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        when(subTaskQueryPort.findById(22L)).thenReturn(inputScopeSnapshot());
        when(conversationMediaRefPort.listScopedInputAttachments(eq(33L), eq(22L), any()))
                .thenReturn(List.of(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                        70L, "a.csv", "text/csv", 1L)));
        when(chatAttachmentMediaPort.loadChatAttachmentContent(70L)).thenReturn(bytes);
        when(sandboxExecutionService.writeArtifact(any(), any(), any())).thenReturn(true);

        Map<String, Object> result = (Map<String, Object>) tools.internalStageAttachmentToSandbox(
                11L, 22L, 70L, " INPUT ");

        assertThat(result.get("origin")).isEqualTo("input");
        assertThat(result.get("path")).isEqualTo("/tmp/staged/input-70-a.csv");
    }

    // ── G-055 ②：三个附件读工具对二进制件不得无差别 UTF-8 解码 ─────────────────

    /** 造一个附件快照（`G-055` ② 用例只关心 MIME / 文件名两个判据字段）。 */
    private static com.helloai.core.agent.port.AttachmentRef ref(Long id, String fileName, String mimeType) {
        return new com.helloai.core.agent.port.AttachmentRef(id, fileName, null, mimeType, 10L,
                com.helloai.common.constant.AttachmentStatus.ACTIVE, true);
    }

    @Test
    @DisplayName("G-055② internal_read_attachment：图片附件 ⇒ 结构化拒绝 + 指路，不解码、不读字节")
    void readAttachmentShouldRefuseImage() {
        when(attachmentPort.findRef(60L)).thenReturn(ref(60L, "chart.png", "image/png"));

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) tools.internalReadAttachment(11L, 60L);

        assertThat(result).containsEntry("nonTextual", true)
                .containsEntry("fileName", "chart.png")
                .containsEntry("mimeType", "image/png");
        assertThat(result.get("note").toString())
                .contains("internal_stage_attachment_to_sandbox")
                .contains("沙箱");
        // 判据只看 MIME/扩展名 ⇒ 连字节都不该读（省一次对象存储往返，同 McpReadModelServiceImpl 口径）
        verify(attachmentPort, never()).loadContent(60L);
    }

    @Test
    @DisplayName("G-055② internal_read_attachment：MIME 缺失（octet-stream）时按扩展名判 — .png 仍拒绝")
    void readAttachmentShouldRefuseMediaByExtensionFallback() {
        when(attachmentPort.findRef(61L)).thenReturn(ref(61L, "photo.PNG", "application/octet-stream"));

        Object result = tools.internalReadAttachment(11L, 61L);

        assertThat(result).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result).get("nonTextual")).isEqualTo(true);
        verify(attachmentPort, never()).loadContent(61L);
    }

    @Test
    @DisplayName("G-055② internal_read_attachment：PDF/ZIP 等非文本二进制同样拒绝（不只堵媒体族）")
    void readAttachmentShouldRefuseNonTextualBinaryToo() {
        when(attachmentPort.findRef(62L)).thenReturn(ref(62L, "spec.pdf", "application/pdf"));
        when(attachmentPort.findRef(63L)).thenReturn(ref(63L, "pkg.zip", "application/zip"));

        assertThat(((Map<?, ?>) tools.internalReadAttachment(11L, 62L)).get("nonTextual")).isEqualTo(true);
        assertThat(((Map<?, ?>) tools.internalReadAttachment(11L, 63L)).get("nonTextual")).isEqualTo(true);
        verify(attachmentPort, never()).loadContent(any());
    }

    @Test
    @DisplayName("G-055② internal_read_attachment：文本附件照常解码（判据收窄不加误伤）")
    void readAttachmentShouldStillDecodeTextual() {
        String content = "列1,列2\n1,2\n";
        when(attachmentPort.findRef(64L)).thenReturn(ref(64L, "data.csv", "text/csv"));
        when(attachmentPort.loadContent(64L)).thenReturn(content.getBytes(StandardCharsets.UTF_8));

        assertThat(tools.internalReadAttachment(11L, 64L)).isEqualTo(content);
    }

    @Test
    @DisplayName("G-055② internal_attachment_digest：图片只给 bytes/sha256，不给 head/tail 伪正文")
    @SuppressWarnings("unchecked")
    void digestShouldNotFakeTextForMedia() {
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        when(attachmentPort.findRef(65L)).thenReturn(ref(65L, "chart.png", "image/png"));
        when(attachmentPort.loadContent(65L)).thenReturn(bytes);

        Map<String, Object> result = (Map<String, Object>) tools.internalAttachmentDigest(65L);

        assertThat(result).containsEntry("nonTextual", true)
                .containsEntry("bytes", bytes.length)
                // 字节级对账仍可用：这是本工具存在的意义，不能因「非文本」而丢
                .containsEntry("sha256", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(result).doesNotContainKeys("chars", "head", "tail");
    }

    @Test
    @DisplayName("G-055② internal_attachment_digest：文本附件仍返回 chars 与头尾片段（原能力不回退）")
    void digestShouldKeepTextualBehaviour() {
        when(attachmentPort.findRef(66L)).thenReturn(ref(66L, "log.txt", "text/plain"));
        when(attachmentPort.loadContent(66L)).thenReturn("hello".getBytes(StandardCharsets.UTF_8));

        String result = (String) tools.internalAttachmentDigest(66L);

        assertThat(result).contains("chars=5").contains("[HEAD]").contains("hello");
    }

    @Test
    @DisplayName("G-055② internal_read_attachment_range：图片 ⇒ 拒绝（码点偏移对二进制无意义），不读字节")
    void rangeShouldRefuseMedia() {
        when(attachmentPort.findRef(67L)).thenReturn(ref(67L, "chart.jpg", "image/jpeg"));

        @SuppressWarnings("unchecked")
        Map<String, Object> result =
                (Map<String, Object>) tools.internalReadAttachmentRange(67L, 0L, 100L);

        assertThat(result).containsEntry("nonTextual", true);
        // 不产出伪切片：既没有 [RANGE] 头，也没有 chars/next
        assertThat(result).doesNotContainKeys("chars", "next", "content");
        verify(attachmentPort, never()).loadContent(67L);
    }

    @Test
    @DisplayName("G-055② 快照查不到（findRef=null）⇒ 退回原文本路径，不因新判据而读不到文件")
    void attachmentReadsShouldFallBackWhenRefMissing() {
        when(attachmentPort.findRef(68L)).thenReturn(null);
        when(attachmentPort.loadContent(68L)).thenReturn("ok".getBytes(StandardCharsets.UTF_8));

        assertThat(tools.internalReadAttachment(11L, 68L)).isEqualTo("ok");
    }
}
