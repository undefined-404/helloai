package com.helloai.core.review.support;

import com.helloai.core.review.service.SubTaskReviewService.ReviewVerdict;
import com.helloai.core.task.port.SubTaskView;

import java.util.regex.Pattern;

/**
 * 「测试维度」确定性信号（`GT-6`②，纯函数、零 token、无 Spring 依赖）。
 *
 * <h2>要解决的问题不是「少写了一句提示词」</h2>
 * <p>计划的口径是：前端任务的「测试」项<b>恒为空</b>——{@code helloai-ui} 无 {@code test} 脚本、
 * {@code src} 下 0 个测试文件、{@code ci-gate.sh} 门禁 4 只跑 {@code type-check} + {@code build}。
 * 于是 reviewer 面对的是一个<b>空集</b>，而空集恒真：只要它没主动去问「测试呢」，
 * 「没有测试失败」就会被读成「验证通过」——这是判据 9 的 fail-open 标准形态，
 * 而且它在 {@code review_record} 里完全看不出来（通过的记录长得跟真跑过测试的一模一样）。</p>
 *
 * <h2>为什么必须是「平台确定性推导 + 校验」，不能只加提示词条款</h2>
 * <p>只在提示词里写「前端任务请记『测试：不适用』」属于<b>靠自觉</b>：模型漏写时没有任何信号，
 * 与「没这条规则」的最终效果相同（判据 37：结论必须落到会被照着做、且漏做会被发现的地方）。
 * 故本类做两件事：</p>
 * <ol>
 *   <li>{@link #render(SubTaskView)} —— 平台先判定「本任务是不是前端交付物」，把这个<b>事实</b>
 *       写进核验证据段（与 {@code verificationSignal} / {@code selfReviewSignal} 同一条路：
 *       平台说事实、模型按事实判）；</li>
 *   <li>{@link #check(SubTaskView, ReviewVerdict)} —— 模型给出 {@code pass=true} 却<b>通篇未提</b>
 *       测试维度时产出一条 finding，让「漏掉这一项」在时间线与统计里可见。</li>
 * </ol>
 *
 * <h2>为什么判据是「有没有提到」而不是「有没有写‘不适用’四个字」</h2>
 * <p>模型可能写成「无测试基建」「本平台不提供测试脚本」「测试项：平台无此能力」——
 * 语义完全正确，逐字匹配会把这批全判成漏写（假阳性会训练出「凑关键词」）。
 * 故匹配的是<b>测试维度本身是否被处理</b>：提到测试 / 用例 / 单测 / spec / 不适用 / 无测试基建
 * 任一即算已处理。</p>
 *
 * <p><b>不判定方向</b>：本类只说「前端交付物 + 未提测试维度 + 判通过 = 需要人看一眼」，
 * 不判断该不该通过。要不要据此转人工由调用方按 finding 档位决定。</p>
 */
public final class ReviewTestDimensionSignal {

    /**
     * 前端 / 界面类交付物信号词表（与 {@code SubTaskDispatchService} 的信号词表同风格：
     * 单源在本类，消费方不得复现）。
     *
     * <p>只收<b>无歧义</b>的前端产物后缀与构建脚本名：{@code .vue/.tsx/.jsx/.css/.scss/.html}
     * 与 {@code package.json}。刻意<b>不收</b> {@code .js/.ts}——它们同样是 Node 脚本 / 配置 / 后端
     * 工具链的常见后缀，收了会让「写了个 Node 小工具」也被判成前端任务（假阳性）。</p>
     */
    static final Pattern FRONTEND_PATTERN = Pattern.compile(
            "(?i)(\\.vue|\\.tsx|\\.jsx|\\.css|\\.scss|\\.less|\\.html?)\\b"
                    + "|package\\.json|vite\\.config|tailwind|element-plus|ant-design|vue-router");

    /**
     * 「测试维度已被处理」信号词表。
     *
     * <p>覆盖三档：①真跑了测试（测试 / 用例 / 单测 / spec / pytest / vitest / jest）；
     * ②明确判为不适用（不适用 / 不涉及 / 无测试基建 / 平台不提供）；③说明了为何无产出
     * （无测试脚本 / 没有测试）。三者都算「已处理」，因为本条要防的是<b>整段跳过</b>，
     * 不是纠正措辞。</p>
     */
    static final Pattern TEST_ADDRESSED_PATTERN = Pattern.compile(
            "(?i)(测试|用例|单测|集成测试|spec|pytest|vitest|jest|junit"
                    + "|不适用|不涉及|无测试基建|没有测试|无测试脚本|不提供测试)");

    private ReviewTestDimensionSignal() {
    }

    /**
     * 本子任务是否属「前端 / 界面类交付物」（内容 / 验收 / 交付物三处任一命中）。
     *
     * <p>与 {@code isExecutionDense} 同口径读三处文本：只看交付物会漏掉「交付物写".vue 页面"」
     * 而验收标准写「页面上有 3 个按钮」这种拆分写法。</p>
     *
     * @param subTask 子任务只读视图（可为 null ⇒ 判为非前端）
     * @return 命中前端信号返回 true
     */
    public static boolean isFrontendDeliverable(SubTaskView subTask) {
        if (subTask == null) {
            return false;
        }
        String text = String.join("\n", nvl(subTask.content()), nvl(subTask.acceptance()),
                nvl(subTask.deliverable()));
        return FRONTEND_PATTERN.matcher(text).find();
    }

    /**
     * 渲染注入核验证据的「测试维度」事实段（平台侧推导，不是让模型自己判断）。
     *
     * @param subTask 子任务只读视图
     * @return 可直接注入提示词的段落；非前端任务返回空串（由调用方按缺省文案处理）
     */
    public static String render(SubTaskView subTask) {
        if (!isFrontendDeliverable(subTask)) {
            return "";
        }
        return "⚠ 平台事实：**本任务交付物判定为前端 / 界面类**，而本平台<b>没有前端测试基建</b>"
                + "（`helloai-ui` 无 `test` 脚本、`src` 下 0 个测试文件、门禁只跑 `type-check` + `build`）。\n"
                + "因此：\n"
                + "- 「测试」这一维度在本任务上**不存在可执行的产出**——不是「等待补齐」，是当前没有这项基建；\n"
                + "- 你**必须**在 `analysis` 中显式写出测试维度的处置（例如「测试：不适用（平台无前端测试脚本）」），"
                + "**不得整段跳过**；\n"
                + "- **禁止**把「没有测试失败」当成「测试通过」——空集恒真，这是平台认定的 fail-open 形态；\n"
                + "- 前端可得的自动规范证据只有 3 个跨端 parity 守卫（事件码 / 供应商 / 技能词表三源一致性），"
                + "它们只覆盖特定词表、**不是通用代码规范**；`eslint` 存在但**不在门禁内** ⇒ 通用前端规范只能靠你读 diff 判。\n"
                + "- 另注：本项通过**不等于**「页面正常」——运行时证据由外部 Agent 截图或人工验收承担，不在本核验范围内。";
    }

    /**
     * 确定性校验：前端交付物判了 {@code pass=true}，但测试维度<b>通篇未提</b> ⇒ 产出 finding。
     *
     * <p>只看 {@code analysis} 与 {@code coverage}：前者是「逐条对照」的主材料，后者是机读覆盖清单
     * ——把规则写进这两个字段之外的地方（如 {@code comment}）不算处理，因为人工复核与统计都不读那里。</p>
     *
     * @param subTask 子任务只读视图
     * @param verdict 已解析的判定（可为 null ⇒ 不校验）
     * @return 命中时返回 finding；未命中返回 {@code null}
     */
    public static ReviewVerdictValidator.Finding check(SubTaskView subTask, ReviewVerdict verdict) {
        if (verdict == null || !Boolean.TRUE.equals(verdict.getPass())) {
            // 驳回不看这一项：驳回本身就意味着交付不达标，测试维度漏写不会造成 fail-open
            return null;
        }
        if (!isFrontendDeliverable(subTask)) {
            return null;
        }
        String handled = String.join("\n",
                nvl(verdict.getAnalysis()),
                verdict.getCoverage() == null ? "" : verdict.getCoverage().toString());
        if (TEST_ADDRESSED_PATTERN.matcher(handled).find()) {
            return null;
        }
        return new ReviewVerdictValidator.Finding(ReviewVerdictValidator.Severity.WARN,
                TEST_DIMENSION_UNADDRESSED,
                "前端交付物判 pass=true，但 analysis / coverage 通篇未提测试维度；"
                        + "平台无前端测试基建 ⇒ 测试项必须显式记为「不适用」，不能因「没有测试失败」判定通过");
    }

    /** finding 稳定代码（前端 / 统计按此聚合，不改文案）。 */
    public static final String TEST_DIMENSION_UNADDRESSED = "test_dimension_unaddressed";

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}