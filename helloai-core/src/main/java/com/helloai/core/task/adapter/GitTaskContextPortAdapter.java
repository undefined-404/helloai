package com.helloai.core.task.adapter;

import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link GitTaskContextPort} 的 task 侧实现（`GT-6` / `GT-7`）。
 *
 * <p><b>为什么实现落在 task 域</b>：端口归消费方（agent），实现归提供方（task），
 * 使 {@code task → agent} 成为<b>顺向合法</b>依赖——反向那根红线才真正消失。
 * 与 {@code TaskTimelinePortAdapter} / {@code SubTaskQueryPortAdapter} 同一口径。</p>
 *
 * <p><b>薄委托，不改语义</b>：每个方法都直接转调 {@code TaskService} 的同名能力，
 * 不在这里补默认值、不重算判据。任何「顺手多做一点」都会让端口两侧各有一份规则
 * （判据 4：同一事实双写必分叉）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitTaskContextPortAdapter implements GitTaskContextPort {

    private final TaskService taskService;

    @Override
    public String findContextText(Long taskId, String key) {
        if (taskId == null || key == null || key.isBlank()) {
            return null;
        }
        Map<String, Object> context = findContext(taskId);
        if (context == null) {
            return null;
        }
        Object raw = context.get(key);
        // 只接受非空字符串：JSONB 里的数字 / 对象 / JSON null 都不是有效值
        // （判据 10 的同源形态——有兜底回落值的字段，判「显式声明」不能靠 toString）
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    @Override
    public Map<String, Object> findContext(Long taskId) {
        if (taskId == null) {
            return null;
        }
        // 用 getView（TaskView 只读投影）而不是 getById（实体）：窄接口先于宽接口
        TaskView view = taskService.getView(taskId);
        if (view == null) {
            return null;
        }
        Map<String, Object> context = view.context();
        // 返回副本：调用方（job）要在快照上做多键判断，不该被后续写库就地改掉。
        // 不能用 Map.copyOf：JSONB 里的 null 值（如 gitRemoteBranchIntent: null）会让它抛 NPE。
        return context == null ? Map.of()
                : Collections.unmodifiableMap(new HashMap<>(context));
    }

    @Override
    public void patchContext(Long taskId, Map<String, Object> patch) {
        if (taskId == null || patch == null || patch.isEmpty()) {
            return;
        }
        taskService.updateContext(taskId, patch);
    }

    @Override
    public void patchContextInNewTx(Long taskId, Map<String, Object> patch) {
        if (taskId == null || patch == null || patch.isEmpty()) {
            return;
        }
        taskService.updateContextInNewTx(taskId, patch);
    }

    @Override
    public List<Long> listTasksPendingRemoteBranch(int limit) {
        List<Long> ids = taskService.listTasksPendingRemoteBranch(limit);
        return ids == null ? List.of() : ids;
    }

    @Override
    public List<Long> listTasksPendingExecutorBranchCleanup(int limit) {
        List<Long> ids = taskService.listTasksPendingExecutorBranchCleanup(limit);
        return ids == null ? List.of() : ids;
    }
}
