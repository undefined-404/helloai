package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link GitAuditTools#statusGateReason} 单测（`GT-6`③ 审计绑定终态）。
 *
 * <h2>要防的形态：把「看起来完整」当成「已经写完」</h2>
 * <p>`GT-0` ② 实测：容器每 8ms 向 3.6KB 文件追加一行，宿主 JGit 连读三次分别看到
 * 81 / 187 / 200 行，<b>每次末行都完整</b>（无截断半行）、读不到 EOF。⇒ 执行中途拿到的
 * 是一份<b>看起来完全合法、只是偏短</b>的快照，基于它判「这条验收点没做」可能是在评审
 * 一个尚未完成的中间状态，而且<b>不报错</b>。</p>
 *
 * <h2>★`DEAD_LETTER` 为什么算「可当完整快照」</h2>
 * <p>状态机里它<b>有</b>出边（可人工重派），枚举注释也明写「非终态」。但审计要的判据是
 * 「此刻有没有人在往这个工作区里写」——死信是熔断停放态，执行已经停了，快照因此稳定。
 * 若按状态机口径把它排除，任何进入死信的子任务都永远拿不到一份可当结论用的 diff，
 * 而那恰恰是人工介入时最需要看的东西。本组用例把这条口径钉住，防止后人「修正」成终态判定。</p>
 */
@DisplayName("GitAuditTools.statusGateReason（GT-6③ 审计绑终态）")
class GitAuditToolsStatusGateTest {

    private static final Long SUB_TASK_ID = 7L;

    private static GitAuditTools tools(SubTaskQueryPort port) {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.setVolumeEnabled(true);
        // 注意：workspaceRoot 挂在 Volume 子对象上（不是 OpenSandboxProperties 的直接属性）
        sandbox.getVolume().setWorkspaceRoot("E:/ws");
        GitTaskContextPort noContext = mock(GitTaskContextPort.class);
        return new GitAuditTools(new GitWorkspaceLocator(git, sandbox), noContext, port);
    }

    private static SubTaskQueryPort portOf(SubTaskStatus status) {
        SubTaskQueryPort port = mock(SubTaskQueryPort.class);
        SubTaskSnapshot snapshot = mock(SubTaskSnapshot.class);
        when(snapshot.status()).thenReturn(status);
        when(port.findById(SUB_TASK_ID)).thenReturn(snapshot);
        return port;
    }

    @Nested
    @DisplayName("已结算态 ⇒ 不加提示")
    class Settled {

        @Test
        @DisplayName("DONE ⇒ 无提示（真正的终态，工作区不会再被写）")
        void done() {
            assertThat(tools(portOf(SubTaskStatus.DONE)).statusGateReason(SUB_TASK_ID)).isNull();
        }

        @Test
        @DisplayName("CANCELLED ⇒ 无提示（终态）")
        void cancelled() {
            assertThat(tools(portOf(SubTaskStatus.CANCELLED)).statusGateReason(SUB_TASK_ID)).isNull();
        }

        @Test
        @DisplayName("★DEAD_LETTER ⇒ 无提示（执行已停、快照稳定；它不是状态机终态但审计可当完整）")
        void deadLetter() {
            assertThat(tools(portOf(SubTaskStatus.DEAD_LETTER)).statusGateReason(SUB_TASK_ID))
                    .as("死信是熔断停放态，执行已停 ⇒ 审计结果可当完整快照；"
                            + "若判成「还要等」，人工介入场景将永远拿不到可用的 diff")
                    .isNull();
        }
    }

    @Nested
    @DisplayName("在飞态 ⇒ 必须加提示（核心反例）")
    class InFlight {

        @Test
        @DisplayName("★IN_PROGRESS ⇒ 必须提示「可能只是偏短的中间快照，不得据此判缺失」")
        void inProgress() {
            String reason = tools(portOf(SubTaskStatus.IN_PROGRESS)).statusGateReason(SUB_TASK_ID);
            assertThat(reason).isNotNull();
            // 三条要素缺一不可：状态名（可定位）、中间快照的理由（为什么要小心）、禁令（不许据此判缺失）
            assertThat(reason).contains("IN_PROGRESS");
            assertThat(reason).contains("中间快照");
            assertThat(reason).contains("不得作为");
            assertThat(reason).contains("验收点没做");
        }

        @Test
        @DisplayName("REVIEW ⇒ 提示（已提交但可能还在返工，工作区仍可能被写）")
        void review() {
            assertThat(tools(portOf(SubTaskStatus.REVIEW)).statusGateReason(SUB_TASK_ID)).isNotNull();
        }

        @Test
        @DisplayName("PENDING ⇒ 提示（还没开始，diff 自然为空——最容易被误读成「没做」）")
        void pending() {
            String reason = tools(portOf(SubTaskStatus.PENDING)).statusGateReason(SUB_TASK_ID);
            assertThat(reason).contains("PENDING");
        }
    }

    @Nested
    @DisplayName("判不了 ⇒ 不编一条提示（同 resolveBase 不编 sha）")
    class Unknown {

        @Test
        @DisplayName("subTaskId 为 null ⇒ 无提示")
        void nullSubTaskId() {
            assertThat(tools(portOf(SubTaskStatus.IN_PROGRESS)).statusGateReason(null)).isNull();
        }

        @Test
        @DisplayName("快照不存在 ⇒ 无提示（不存在不等于「未完成」）")
        void missingSnapshot() {
            SubTaskQueryPort port = mock(SubTaskQueryPort.class);
            when(port.findById(SUB_TASK_ID)).thenReturn(null);
            assertThat(tools(port).statusGateReason(SUB_TASK_ID)).isNull();
        }

        @Test
        @DisplayName("★端口抛异常 ⇒ 无提示且不外抛（审计本身仍可用，只是少了这条限定）")
        void portThrows() {
            SubTaskQueryPort port = mock(SubTaskQueryPort.class);
            when(port.findById(SUB_TASK_ID)).thenThrow(new IllegalStateException("db down"));
            assertThat(tools(port).statusGateReason(SUB_TASK_ID)).isNull();
        }
    }
}