package com.helloai.core.planner.policy;

import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.task.port.SubTaskView;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * `RT-7` / 第 4 版 §3.4.2：BUILD 形态与同域判定的单源（纯函数、不调 LLM）。
 *
 * <p>`G5_OVER_SPLIT` 与 `G5_CONTRACT_UNNECESSARY` 共用这里的判断，不在 linter 里各自再写一套
 * 模块计数或同域口径。</p>
 */
public final class PlanShapePolicy {

    public enum Shape {
        SINGLE_MODULE,
        MULTI_MODULE,
        MULTI_SERVICE
    }

    private static final List<String> MULTI_SERVICE_HINTS = List.of(
            "微服务", "服务间", "多服务", "跨服务", "多模块", "多组件", "并行执行", "独立执行者");

    private PlanShapePolicy() {
    }

    public static Shape shapeOf(PlanCheckContext context) {
        return shapeOf(context == null ? null : context.evidencePack(),
                context == null ? "" : context.taskDescription());
    }

    public static Shape shapeOf(EvidencePack pack, String description) {
        int moduleCount = pack == null ? 0 : pack.moduleNames().size();
        if (moduleCount <= 1) {
            return Shape.SINGLE_MODULE;
        }
        String text = description == null ? "" : description;
        for (String hint : MULTI_SERVICE_HINTS) {
            if (text.contains(hint)) {
                return Shape.MULTI_SERVICE;
            }
        }
        return Shape.MULTI_MODULE;
    }

    public static int suggestedMax(Shape shape) {
        if (shape == null) {
            return 4;
        }
        return switch (shape) {
            case SINGLE_MODULE -> 4;
            case MULTI_MODULE -> 6;
            case MULTI_SERVICE -> 10;
        };
    }

    /**
     * `G5_OVER_SPLIT` 的数量上限：人工钉死数量优先；否则按形态建议上限。
     */
    public static int effectiveMax(PlanCheckContext context) {
        Integer pinned = context == null ? null : context.pinnedSubtaskCount();
        if (pinned != null && pinned > 0) {
            return pinned;
        }
        return suggestedMax(shapeOf(context));
    }

    /** 同域：fileScope 父目录重叠，或两条草案存在直接依赖（单链串联）。 */
    public static boolean sameDomain(SubTaskView a, SubTaskView b) {
        if (a == null || b == null) {
            return false;
        }
        if (dependsOn(a, b) || dependsOn(b, a)) {
            return true;
        }
        Set<String> left = parentDirs(a);
        if (left.isEmpty()) {
            return false;
        }
        Set<String> right = parentDirs(b);
        for (String dir : left) {
            if (right.contains(dir)) {
                return true;
            }
        }
        return false;
    }

    private static boolean dependsOn(SubTaskView from, SubTaskView target) {
        if (from.id() == null || target.id() == null || from.dependsOn() == null) {
            return false;
        }
        return from.dependsOn().contains(target.id());
    }

    private static Set<String> parentDirs(SubTaskView draft) {
        Set<String> dirs = new HashSet<>();
        if (draft.context() == null) {
            return dirs;
        }
        Object raw = draft.context().get(SubTaskContextKeys.FILE_SCOPE);
        if (!(raw instanceof java.util.Map<?, ?> scope)) {
            return dirs;
        }
        addParentDirs(dirs, scope.get("create"));
        addParentDirs(dirs, scope.get("modify"));
        return dirs;
    }

    private static void addParentDirs(Set<String> dirs, Object rawPaths) {
        if (!(rawPaths instanceof List<?> paths)) {
            return;
        }
        for (Object raw : paths) {
            if (!(raw instanceof CharSequence text)) {
                continue;
            }
            String path = text.toString().trim().replace('\\', '/');
            while (path.startsWith("./")) {
                path = path.substring(2);
            }
            int slash = path.lastIndexOf('/');
            if (slash > 0) {
                dirs.add(path.substring(0, slash).toLowerCase(Locale.ROOT));
            }
        }
    }
}
