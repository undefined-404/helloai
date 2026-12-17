package com.helloai.common.util;

import com.helloai.common.constant.SubTaskContextKeys;

import java.util.Map;

/**
 * 内部执行者沙箱规格解析（子任务上下文）。
 *
 * <p><b>优先级</b>：显式 {@code executorSpec} → {@code acceptanceCommand.spec} → 返回 {@code null}
 * （由沙箱层走全局默认规格）。显式值用于执行环境与验收环境不一致的任务；无显式值时沿用验收规格，
 * 是为了兼容现有只产出 {@code acceptanceCommand} 的草案，避免再维护一份必须同步的副本。</p>
 *
 * <p><b>只解析名字、不解析配置</b>：规格是否存在、镜像/网络/资源是什么，由沙箱层按
 * {@code spec-presets} 解析并 fail-close；本类不持有配置，避免与沙箱实现产生第二事实源。</p>
 */
public final class ExecutorSandboxSpec {

    private ExecutorSandboxSpec() {
    }

    /**
     * 从子任务上下文解析内部执行者应使用的规格名。
     *
     * @param context 子任务上下文（可空）
     * @return 规格名；未声明返回 {@code null}（调用方按平台默认规格处理）
     */
    public static String resolveName(Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return null;
        }
        Object explicit = context.get(SubTaskContextKeys.EXECUTOR_SPEC);
        if (explicit instanceof String name && !name.isBlank()) {
            return name.trim();
        }
        AcceptanceCommand acceptance = AcceptanceCommand.parse(
                context.get(SubTaskContextKeys.ACCEPTANCE_COMMAND));
        if (acceptance != null && acceptance.spec() != null && !acceptance.spec().isBlank()) {
            return acceptance.spec().trim();
        }
        return null;
    }
}
