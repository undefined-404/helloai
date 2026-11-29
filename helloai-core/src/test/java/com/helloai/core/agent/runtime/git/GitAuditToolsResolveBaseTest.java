package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link GitAuditTools#resolveBase} 单测（`GT-6`）。
 *
 * <p><b>为什么这条方法值得单测</b>：它的默认值写错时<b>不报错</b>——审计照常返回一份看起来
 * 合法的报告，只是基线是「本子任务自己的提交」，于是差异恒为空，reviewer 读成「一行没改 / 这条
 * 没做」。这正是 `GT-6` 那句「执行中途调用审计不产出缺交付类结论」要防的形态。</p>
 *
 * <p><b>三档优先级各自量一件事</b>：① 模型显式传值不被覆盖；② 有记账值就用记账值（冻结在
 * reviewer 看到的那一刻）；③ 两者都没有才回落到任务分支名。<b>不把三档写成一条断言</b>：
 * 合成一条时「记账值根本没被读」与「读到了但回落生效」看起来一样。</p>
 */
@DisplayName("GitAuditTools.resolveBase（GT-6 审计基线三档）")
class GitAuditToolsResolveBaseTest {

    private static final Long TASK_ID = 42L;

    // ---------------------------------------------------------------- 第 1 档：显式传值

    @Test
    @DisplayName("模型显式传 base ⇒ 原样使用，不读记账值也不回落（不自作聪明覆盖）")
    void explicitBaseWins() {
        Fixture f = new Fixture(withWorkspaceRoot());
        f.taskContext.put(GitBoundarySyncService.KEY_AUDIT_BASE, "aaaa1111");

        assertThat(f.tools.resolveBase(TASK_ID, "  helloai/t42-s1-a1  "))
                .isEqualTo("helloai/t42-s1-a1");
        // 显式值时不该再去查库：查了也只是浪费，且会让「模型传了值却拿到别的基线」成为可能
        org.mockito.Mockito.verify(f.port, org.mockito.Mockito.never()).findContextText(any(), any());
    }

    @Test
    @DisplayName("显式传空白 ⇒ 视同未传，走记账值（空白不是有效基线）")
    void blankExplicitFallsThrough() {
        Fixture f = new Fixture(withWorkspaceRoot());
        f.taskContext.put(GitBoundarySyncService.KEY_AUDIT_BASE, "bbbb2222");

        assertThat(f.tools.resolveBase(TASK_ID, "   ")).isEqualTo("bbbb2222");
    }

    // ---------------------------------------------------------------- 第 2 档：记账值

    @Test
    @DisplayName("★有记账值 ⇒ 用记账值，而不是任务分支名（分支 tip 会前移，记账值冻结）")
    void recordedBaseBeatsBranchTip() {
        Fixture f = new Fixture(withWorkspaceRoot());
        f.taskContext.put(GitBoundarySyncService.KEY_AUDIT_BASE, "cccc3333");

        String base = f.tools.resolveBase(TASK_ID, null);

        assertThat(base).isEqualTo("cccc3333");
        // 关键区分：回落值会是分支名，这里必须不是它
        assertThat(base).isNotEqualTo(BranchNaming.task(TASK_ID));
    }

    @Test
    @DisplayName("记账值前后有空白 ⇒ 去空白后使用（JSONB 里存进来的值可能带空白）")
    void recordedBaseIsTrimmed() {
        Fixture f = new Fixture(withWorkspaceRoot());
        f.taskContext.put(GitBoundarySyncService.KEY_AUDIT_BASE, "  dddd4444  ");

        assertThat(f.tools.resolveBase(TASK_ID, null)).isEqualTo("dddd4444");
    }

    @Test
    @DisplayName("记账值不是字符串（脏数据 / 历史结构） ⇒ 当作未记账，回落分支名")
    void nonStringRecordedValueIsIgnored() {
        Fixture f = new Fixture(withWorkspaceRoot());
        f.taskContext.put(GitBoundarySyncService.KEY_AUDIT_BASE, Map.of("sha", "eeee"));

        assertThat(f.tools.resolveBase(TASK_ID, null)).isEqualTo(BranchNaming.task(TASK_ID));
    }

    // ---------------------------------------------------------------- 第 3 档：兜底

    @Test
    @DisplayName("无记账值 ⇒ 回落到任务分支名（不是 null，也不必自己拼字符串）")
    void fallsBackToTaskBranch() {
        Fixture f = new Fixture(withWorkspaceRoot());

        assertThat(f.tools.resolveBase(TASK_ID, null)).isEqualTo(BranchNaming.task(TASK_ID));
    }

    @Test
    @DisplayName("★无工作区 ⇒ 返回 null，不编一个基线出来（让 audit 自报无法解析）")
    void noWorkspaceYieldsNull() {
        // 不配 workspace-root：repoDir 为 null，连分支名都不该给
        Fixture f = new Fixture(new OpenSandboxProperties());

        assertThat(f.tools.resolveBase(TASK_ID, null)).isNull();
    }

    @Test
    @DisplayName("taskId 为空 ⇒ 返回 null（不知道读哪个任务，不猜）")
    void nullTaskIdYieldsNull() {
        Fixture f = new Fixture(withWorkspaceRoot());

        assertThat(f.tools.resolveBase(null, null)).isNull();
    }

    @Test
    @DisplayName("查库抛异常 ⇒ 不向上冒泡，回落分支名（读不到记账值只是精度下降）")
    void storeFailureFallsBack() {
        Fixture f = new Fixture(withWorkspaceRoot());
        when(f.port.findContextText(any(), any())).thenThrow(new IllegalStateException("db down"));

        assertThat(f.tools.resolveBase(TASK_ID, null)).isEqualTo(BranchNaming.task(TASK_ID));
    }

    @Test
    @DisplayName("任务不存在（getView 返回 null） ⇒ 回落分支名")
    void missingTaskFallsBack() {
        Fixture f = new Fixture(withWorkspaceRoot());
        when(f.port.findContextText(any(), any())).thenReturn(null);

        assertThat(f.tools.resolveBase(TASK_ID, null)).isEqualTo(BranchNaming.task(TASK_ID));
    }

    // ---------------------------------------------------------------- 夹具

    private static OpenSandboxProperties withWorkspaceRoot() {
        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.setVolumeEnabled(true);
        sandbox.getVolume().setWorkspaceRoot("/data/helloai-ws");
        return sandbox;
    }

    /**
     * 一套真实 {@link GitAuditTools}，只有 {@link GitTaskContextPort} 是假的。
     *
     * <p>工作区定位器用真的：本组用例要钉的正是「配了根 / 没配根」两种形态下的返回值，
     * mock 掉它等于把被测条件一起 mock 了。</p>
     *
     * <p><b>为什么假的是端口而不是 {@code TaskService}</b>：`GT-6` 收口时把读通道从
     * {@code TaskService} 换成了 {@code agent.port.GitTaskContextPort}（消除
     * {@code agent → task} 反向依赖）。测试跟着换而不是保留两条装配路径——
     * 保留旧路径等于允许生产代码与测试走不同通道，那样测试绿了也不代表线上绿。</p>
     */
    private static final class Fixture {

        final GitTaskContextPort port = mock(GitTaskContextPort.class);
        final Map<String, Object> taskContext = new HashMap<>();
        final GitAuditTools tools;

        Fixture(OpenSandboxProperties sandbox) {
            GitProperties git = new GitProperties();
            git.setEnabled(true);
            GitWorkspaceLocator locator = new GitWorkspaceLocator(git, sandbox);
            // `GT-6`③：状态端口给 mock——本套件只钉 resolveBase 的三档优先级。
            // 不传 NULL：那会让「审计读子任务状态」这条依赖在测试里消失
            SubTaskQueryPort statusPort = mock(SubTaskQueryPort.class);
            this.tools = new GitAuditTools(locator, port, statusPort);
            // 默认：端口读到的值来自用例可写的 taskContext（只读一个键的契约）
            //
            // ★这里刻意回放 adapter 的「只接受非空字符串 + trim」语义，而不是直接返回
            //   taskContext.get(key)。理由：本组用例要钉的是 resolveBase 的三档优先级，
            //   而「脏值不算有效基线」这条判据的实现点在 adapter（GitTaskContextPortAdapter）。
            //   夹具若不回放它，recordedBaseIsTrimmed 会在「实现正确」时也红，
            //   那说明夹具与生产通道不一致——测试绿了也不代表线上绿。
            when(port.findContextText(any(), any())).thenAnswer(inv -> {
                Object raw = taskContext.get((String) inv.getArgument(1));
                if (raw instanceof String s && !s.isBlank()) {
                    return s.trim();
                }
                return null;
            });
        }
    }
}