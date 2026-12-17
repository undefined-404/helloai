package com.helloai.core.planner.policy;

/**
 * 平台级内联约束单源（`SP-4`）。
 *
 * <p>这些约束由平台在拆解提示词中逐字注入，草案只能追加任务特有约束，不得改写；
 * 平台 / 项目级约束文档仍走 {@code G-037} 的 {@code constraintRefs}，本类只承载
 * 「不依赖具体文档章节」的内联正文。</p>
 */
public final class PlatformInlineConstraints {

    /** 平台基础内联约束正文（所有任务逐字注入；修改需同步提示词与验收）。 */
    private static final String BASE_TEXT = """
            - 验收命令不得包含 git（验收层按 no-git 契约禁止 git），只断言文件与内容。
            - 运行环境遵循任务声明的 executionEnv；未声明时不得臆造路径 / 连接串。
            - 不得把平台级约束正文复制进任务特有 constraints；任务只能追加，不得改写本块。
            """;

    /**
     * 外部执行者专属约束（仅全外部 CLI 执行者任务追加）。
     *
     * <p>内部 LLM 不运行 git，这些规则由平台/外部执行者契约各自承担；混入内部任务 prompt 会造成
     * 「要求内部 LLM 自己 push」的错误指令。</p>
     */
    private static final String EXTERNAL_TEXT = """
            - 外部执行者只提交平台下发的执行者分支，不创建/提交任务分支，不 merge / 开 PR。
            - 提交信息必须带 SubTask-Id / Agent-Id 两个 trailer；先 push 再 submitResult。
            """;

    /**
     * 全部已知平台约束（基础 + 外部专属），供 {@code PlatformInlineConstraintSanitizer} 识别
     * 被模型复制进任务 constraints 的行；提示词注入只用 {@link #render()}。
     */
    public static final String TEXT = BASE_TEXT + EXTERNAL_TEXT;

    private PlatformInlineConstraints() {
    }

    /** 渲染基础约束（末尾带换行，便于占位符替换）。 */
    public static String render() {
        return BASE_TEXT + "\n";
    }

    /** 渲染外部执行者专属约束（仅追加到全外部任务 prompt）。 */
    public static String renderExternal() {
        return EXTERNAL_TEXT;
    }
}
