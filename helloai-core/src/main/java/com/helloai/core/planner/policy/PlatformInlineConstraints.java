package com.helloai.core.planner.policy;

/**
 * 平台级内联约束单源（`SP-4`）。
 *
 * <p>这些约束由平台在拆解提示词中逐字注入，草案只能追加任务特有约束，不得改写；
 * 平台 / 项目级约束文档仍走 {@code G-037} 的 {@code constraintRefs}，本类只承载
 * 「不依赖具体文档章节」的内联正文。</p>
 */
public final class PlatformInlineConstraints {

    /** 平台级内联约束正文（逐字注入；修改需同步提示词与验收）。 */
    public static final String TEXT = """
            - 验收命令不得包含 git（执行沙箱无 git），只断言文件与内容。
            - 外部执行者只提交平台下发的执行者分支，不创建/提交任务分支，不 merge / 开 PR。
            - 提交信息必须带 SubTask-Id / Agent-Id 两个 trailer；先 push 再 submitResult。
            - 运行环境遵循任务声明的 executionEnv；未声明时不得臆造路径 / 连接串。
            - 不得把平台级约束正文复制进任务特有 constraints；任务只能追加，不得改写本块。
            """;

    private PlatformInlineConstraints() {
    }

    /** 渲染为提示词段落（末尾带换行，便于占位符替换）。 */
    public static String render() {
        return TEXT + "\n";
    }
}
