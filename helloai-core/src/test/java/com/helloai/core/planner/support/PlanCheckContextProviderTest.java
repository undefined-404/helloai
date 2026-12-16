package com.helloai.core.planner.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.agent.runtime.recon.RepoReconService;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanCheckContext;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.system.port.TaskWorkspacePort;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PlanCheckContextProvider（RT-7）")
class PlanCheckContextProviderTest {

    private static final long TASK_ID = 100L;

    @Mock
    private TaskWorkspacePort taskWorkspacePort;
    @Mock
    private RepoReconService repoReconService;

    private final ObjectMapper mapper = new ObjectMapper();
    private PlanCheckContextProvider provider;

    @BeforeEach
    void setUp() {
        provider = new PlanCheckContextProvider(mapper, taskWorkspacePort, repoReconService);
    }

    @Test
    @DisplayName("从任务规划输入区还原 RequirementSpec / ChangePlan / EvidencePack")
    void readsSnapshotsAndEvidence() {
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of("goal", "商品导入", "scope", List.of("导入商品"))),
                "商品导入", "描述");
        ChangePlan plan = new ChangePlan("商品导入", List.of(), "复用导入入口", List.of(), List.of(),
                List.of(), "运行导入测试", List.of());
        PlanSnapshot snapshot = new PlanSnapshot("FINAL", 1,
                new PlanSnapshot.Evidence("abc", "READY", List.of()), plan);
        Map<String, Object> context = new HashMap<>();
        context.put(RepoDeclaration.KEY_REPO_URL, "https://example.test/repo");
        context.put(TaskContextKeys.REQUIREMENT_SPEC, mapper.convertValue(spec,
                new TypeReference<Map<String, Object>>() { }));
        context.put(TaskContextKeys.CHANGE_PLAN, mapper.convertValue(snapshot,
                new TypeReference<Map<String, Object>>() { }));
        TaskView task = task(context);
        EvidencePack pack = new EvidencePack("abc", "READY", List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        when(taskWorkspacePort.findWorkspaceIdByTaskId(TASK_ID)).thenReturn(7L);
        when(repoReconService.ensureRecon(7L, "abc")).thenReturn(pack);

        PlanCheckContext checkContext = provider.fromTask(task);

        assertThat(checkContext.requirementSpec().source()).isEqualTo(RequirementSpec.Source.FINAL);
        assertThat(checkContext.changePlan().goal()).isEqualTo("商品导入");
        assertThat(checkContext.evidencePack()).isSameAs(pack);
        assertThat(checkContext.gitRepo()).isTrue();
    }

    @Test
    @DisplayName("无规划输入快照时回落 RAW，且不猜证据包")
    void fallsBackToRawWithoutSnapshots() {
        TaskView task = task(Map.of());

        PlanCheckContext checkContext = provider.fromTask(task);

        assertThat(checkContext.requirementSpec().source()).isEqualTo(RequirementSpec.Source.RAW);
        assertThat(checkContext.changePlan()).isNull();
        assertThat(checkContext.evidencePack()).isNull();
    }

    private static TaskView task(Map<String, Object> context) {
        return new TaskView(TASK_ID, "任务", "描述", null, null, null, null, null,
                TaskStatus.AWAITING_PLAN_CONFIRM, null, null, context, List.of(), null, null,
                TaskArchetype.BUILD);
    }
}
