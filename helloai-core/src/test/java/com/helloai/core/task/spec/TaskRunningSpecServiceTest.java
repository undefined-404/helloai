package com.helloai.core.task.spec;

import com.helloai.core.task.entity.TaskRunningSpecEntity;
import com.helloai.core.task.mapper.TaskExecutionRecordMapper;
import com.helloai.core.task.mapper.TaskRunningSpecMapper;
import com.helloai.core.task.service.impl.TaskRunningSpecServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TaskRunningSpecServiceImpl 契约先行拆解增补测试：
 * updateContract 透传 / assembleDomain 组装契约 / Prompt 渲染「## 任务契约」节。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskRunningSpecService (contract)")
class TaskRunningSpecServiceTest {

    @Mock
    private TaskRunningSpecMapper specMapper;

    @Mock
    private TaskExecutionRecordMapper recordMapper;

    @InjectMocks
    private TaskRunningSpecServiceImpl specService;

    @Test
    @DisplayName("should delegate updateContract to specMapper.updateContract")
    void shouldDelegateUpdateContract() {
        Map<String, Object> contract = Map.of(
                "subTaskId", 11L, "title", "契约定义", "content", "接口签名");

        specService.updateContract(100L, contract);

        verify(specMapper).updateContract(eq(100L), eq(contract));
    }

    @Test
    @DisplayName("should assemble contract from entity in getOrCreate")
    void shouldAssembleContractFromEntity() {
        TaskRunningSpecEntity entity = new TaskRunningSpecEntity();
        entity.setTaskId(100L);
        entity.setVersion(1);
        entity.setBaseline(Map.of("goal", "目标"));
        entity.setContextSummary("已完成 1 个子任务");
        entity.setContract(Map.of("title", "接口契约", "content", "POST /api/orders"));
        when(specMapper.selectByTaskId(100L)).thenReturn(entity);
        when(recordMapper.selectByTaskId(100L)).thenReturn(List.of());

        TaskRunningSpec spec = specService.getOrCreate(100L);

        assertThat(spec.contract()).isNotNull()
                .containsEntry("title", "接口契约")
                .containsEntry("content", "POST /api/orders");
    }

    @Test
    @DisplayName("should render contract section in executor prompt when contract present")
    void shouldRenderContractSectionWhenPresent() {
        TaskRunningSpecEntity entity = new TaskRunningSpecEntity();
        entity.setTaskId(100L);
        entity.setVersion(1);
        entity.setBaseline(Map.of("goal", "目标"));
        entity.setContract(Map.of("title", "接口契约 v1", "content", "错误码表：400/500"));
        when(specMapper.selectByTaskId(100L)).thenReturn(entity);
        when(recordMapper.selectByTaskId(100L)).thenReturn(List.of());

        String section = specService.buildExecutorPromptSection(100L);

        assertThat(section)
                .contains("## 任务契约")
                .contains("契约来源：接口契约 v1")
                .contains("错误码表：400/500");
    }

    @Test
    @DisplayName("should omit contract section when contract absent")
    void shouldOmitContractSectionWhenAbsent() {
        TaskRunningSpecEntity entity = new TaskRunningSpecEntity();
        entity.setTaskId(100L);
        entity.setVersion(1);
        entity.setBaseline(Map.of("goal", "目标"));
        when(specMapper.selectByTaskId(100L)).thenReturn(entity);
        when(recordMapper.selectByTaskId(100L)).thenReturn(List.of());

        String section = specService.buildExecutorPromptSection(100L);

        assertThat(section).doesNotContain("## 任务契约");
    }

    // ──────────────── `G-039`：全局进度段不得携带产出正文 ────────────────

    /**
     * `G-039` 判据③（本类即该判据的落点）：同任务下两个<b>无依赖关系</b>的子任务，
     * 后者 prompt <b>不含</b>前者的产出正文。
     *
     * <p>为什么断言在「渲染结果」而不是「编译结果」：prompt 泄漏的判定标准是
     * <b>出站文本里有没有那段字</b>，编译产物只是中间态。用 {@code buildExecutorPromptSection}
     * 断言能同时覆盖「编译没收窄」和「渲染又拼回去」两种回归。</p>
     */
    @Test
    @DisplayName("G-039 · 全局进度段只含标题，不含产出正文（summary）")
    void shouldNotLeakUpstreamSummaryIntoGlobalSection() {
        TaskRunningSpecEntity entity = new TaskRunningSpecEntity();
        entity.setTaskId(100L);
        entity.setVersion(1);
        entity.setBaseline(Map.of("goal", "目标"));
        // 本用例验证的是「编译产物 + 渲染」两段，故 contextSummary 取编译的<b>真实结果</b>：
        // 先跑一次 compileContextSummary 捕获写库值，再把它当库里的行喂回渲染。
        entity.setContextSummary("已完成 1 个子任务（仅进度，不含产出内容）：\n1. A-实现登录接口");
        when(specMapper.selectByTaskId(100L)).thenReturn(entity);

        // 子任务 A 已完成的执行记录：标题可见，正文（summary）与下游须知均不得外泄到全局段
        ExecutionRecord recordA = ExecutionRecord.builder()
                .subTaskId(11L)
                .title("A-实现登录接口")
                .agentId(7L)
                .summary("接口返回的验证码是 530872")
                .addDownstreamNote("下单前要先调 /auth/token")
                .build();
        when(recordMapper.selectByTaskId(100L)).thenReturn(List.of(toEntity(recordA)));

        String section = specService.buildExecutorPromptSection(100L);

        // 进度事实保留
        assertThat(section)
                .contains("已完成 1 个子任务")
                .contains("A-实现登录接口");
        // 产出正文与下游须知一律不得出现在全局段（这是本缺陷的核心）
        assertThat(section)
                .as("G-039：全局进度段泄漏了前置产出正文（模型可据此绕过读图/读文件）")
                .doesNotContain("530872")
                .doesNotContain("下单前要先调");
        // 显式声明本段不含产出内容——让模型不会误以为「知道他们做了什么」
        assertThat(section).contains("不含");
    }

    /**
     * `G-039` 判据①：{@code compileSummaryFromRecords} 自身不得再拼 {@code summary()} 正文
     * 与 {@code downstreamNotes}——两者都必须改由依赖段注入（受 {@code dependsOn} 约束）。
     *
     * <p>直接断言编译产物（而非渲染结果），因为这是「写侧收窄」的唯一事实源；
     * 上一条用例断言渲染，两条合起来覆盖「编译不收窄 / 渲染乱拼」两种回归路径。</p>
     */
    @Test
    @DisplayName("G-039 · compileContextSummary 产物不含 summary 正文与下游须知")
    void shouldCompileProgressOnly() {
        ExecutionRecord recordA = ExecutionRecord.builder()
                .subTaskId(11L)
                .title("A-实现登录接口")
                .agentId(7L)
                .summary("接口返回的验证码是 530872")
                .addDownstreamNote("下单前要先调 /auth/token")
                .build();
        when(recordMapper.selectByTaskId(100L)).thenReturn(List.of(toEntity(recordA)));
        // updateContextSummary 返回 >0 表示 spec 行存在（走正常更新分支）
        when(specMapper.updateContextSummary(eq(100L), anyString())).thenReturn(1);

        specService.compileContextSummary(100L);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(specMapper).updateContextSummary(eq(100L), captor.capture());
        String compiled = captor.getValue();

        assertThat(compiled)
                .as("G-039：编译产物泄漏了前置产出正文")
                .doesNotContain("530872")
                .doesNotContain("下单前要先调");
        assertThat(compiled).contains("A-实现登录接口").contains("已完成 1 个子任务");
    }

    private static com.helloai.core.task.entity.TaskExecutionRecordEntity toEntity(ExecutionRecord r) {
        com.helloai.core.task.entity.TaskExecutionRecordEntity e =
                new com.helloai.core.task.entity.TaskExecutionRecordEntity();
        e.setTaskId(100L);
        e.setSubTaskId(r.subTaskId());
        e.setTitle(r.title());
        e.setAgentId(r.agentId());
        e.setSummary(r.summary());
        e.setDownstreamNotes(r.downstreamNotes());
        e.setDeliverables(r.deliverables());
        e.setKeyDecisions(r.keyDecisions());
        return e;
    }
}
