package com.helloai.core.review.support;

import com.helloai.core.review.service.SubTaskReviewService.ReviewVerdict;
import com.helloai.core.task.port.SubTaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * `GT-6`② 测试维度信号的单测。
 *
 * <h2>为什么这组用例必须存在（而不是「加了一句提示词就够了」）</h2>
 * <p>前端任务的「测试」项恒为空（平台无前端测试基建），而<b>空集恒真</b> ⇒ 只要模型不去提这一项，
 * 「没有测试失败」就会被读成「验证通过」。这是判据 9 的 fail-open 标准形态，且在
 * {@code review_record} 里完全看不出来。故本类的两条判据各有正反例：
 * ①前端识别（不能把 Node 小工具误判成前端）；②「已处理」识别（不能靠凑关键词过）。</p>
 *
 * <h2>★本组用例的写法要求</h2>
 * <p>判据 35：反例必须落在<b>要禁的那条路径</b>上。「判通过但未提测试」这条反例必须真的走
 * {@code pass=true} + 空 analysis 的组合；若写成 {@code pass=false}，它会被「驳回不看这一项」
 * 提前拦掉，测的就不是目标路径了。</p>
 */
@DisplayName("GT-6② 测试维度信号")
class ReviewTestDimensionSignalTest {

    private static SubTaskView view(String content, String acceptance, String deliverable) {
        SubTaskView v = mock(SubTaskView.class);
        when(v.content()).thenReturn(content);
        when(v.acceptance()).thenReturn(acceptance);
        when(v.deliverable()).thenReturn(deliverable);
        return v;
    }

    private static ReviewVerdict verdict(Boolean pass, String analysis, String coverageJson) {
        ReviewVerdict v = new ReviewVerdict();
        v.setPass(pass);
        v.setAnalysis(analysis);
        if (coverageJson != null) {
            // 用真实 ObjectMapper 造 JsonNode，避免手搓 JsonNode 与解析侧形态不一致
            try {
                v.setCoverage(new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(coverageJson));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return v;
    }

    @Nested
    @DisplayName("前端交付物识别")
    class FrontendDetection {

        @Test
        @DisplayName("交付物是 .vue 页面 ⇒ 判为前端")
        void shouldDetectVueDeliverable() {
            assertThat(ReviewTestDimensionSignal.isFrontendDeliverable(
                    view("改一下任务列表页", "页面能正常渲染", "src/views/TaskList.vue"))).isTrue();
        }

        @Test
        @DisplayName("交付物是 package.json / vite 配置 ⇒ 判为前端")
        void shouldDetectFrontendToolchain() {
            assertThat(ReviewTestDimensionSignal.isFrontendDeliverable(
                    view("升级构建", "构建通过", "package.json + vite.config.ts"))).isTrue();
        }

        @Test
        @DisplayName("★只写 .py 脚本 ⇒ 不得判为前端（防止 Node 工具链误伤成前端）")
        void shouldNotTreatPlainScriptAsFrontend() {
            assertThat(ReviewTestDimensionSignal.isFrontendDeliverable(
                    view("写个清理脚本", "能跑通", "cleanup.py"))).isFalse();
        }

        @Test
        @DisplayName("★只写 .ts 但无前端产物信号 ⇒ 不得判为前端（.ts 也是工具链常见后缀）")
        void shouldNotTreatBareTsAsFrontend() {
            assertThat(ReviewTestDimensionSignal.isFrontendDeliverable(
                    view("写个类型声明", "编译通过", "types.ts"))).isFalse();
        }

        @Test
        @DisplayName("subTask 为 null ⇒ 判为非前端，不抛异常")
        void shouldTolerateNullSubTask() {
            assertThat(ReviewTestDimensionSignal.isFrontendDeliverable(null)).isFalse();
        }
    }

    @Nested
    @DisplayName("证据段渲染")
    class Render {

        @Test
        @DisplayName("前端任务 ⇒ 渲染出「无测试基建」事实，并点名禁止把空集当通过")
        void shouldRenderFactForFrontend() {
            String text = ReviewTestDimensionSignal.render(
                    view("改页面", "能渲染", "src/App.vue"));
            assertThat(text).contains("前端");
            assertThat(text).contains("没有前端测试基建");
            // 这两句是本段存在的理由，不能只剩一句「请记不适用」
            assertThat(text).contains("空集恒真");
            // 渲染段不出现 finding 代码（那是校验侧的事），但要明确写出「不得整段跳过」
            assertThat(text).contains("不得整段跳过");
        }

        @Test
        @DisplayName("非前端任务 ⇒ 返回空串（由调用方给缺省文案）")
        void shouldReturnEmptyForNonFrontend() {
            assertThat(ReviewTestDimensionSignal.render(view("跑数据", "输出 csv", "out.csv")))
                    .isEmpty();
        }
    }

    @Nested
    @DisplayName("判定校验")
    class Check {

        @Test
        @DisplayName("★前端 + 判通过 + analysis 未提测试 ⇒ 必须标出（核心反例）")
        void shouldFlagWhenTestDimensionSkipped() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"),
                    verdict(true, "验收标准 1：页面结构正确，依据 src/App.vue 第 3 行。", "[]"));
            assertThat(f).isNotNull();
            assertThat(f.severity()).isEqualTo(ReviewVerdictValidator.Severity.WARN);
            assertThat(f.code()).isEqualTo(ReviewTestDimensionSignal.TEST_DIMENSION_UNADDRESSED);
        }

        @Test
        @DisplayName("前端 + 判通过 + analysis 写了「测试：不适用」⇒ 不标出")
        void shouldNotFlagWhenExplicitlyNotApplicable() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"),
                    verdict(true, "测试：不适用（平台无前端测试脚本）。验收标准 1 见 App.vue 第 3 行。", "[]"));
            assertThat(f).isNull();
        }

        @Test
        @DisplayName("★前端 + 判通过 + 换种说法（无测试基建）⇒ 也认，不逼模型凑关键词")
        void shouldAcceptAlternativeWording() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"),
                    verdict(true, "本平台无测试基建，故无测试产出；页面结构见 App.vue。", "[]"));
            assertThat(f).isNull();
        }

        @Test
        @DisplayName("前端 + 只写在 comment 里 ⇒ 仍标出（人工复核与统计都不读 comment）")
        void shouldStillFlagWhenOnlyInComment() {
            ReviewVerdict v = verdict(true, "页面结构正确。", "[]");
            v.setComment("测试：不适用");
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"), v);
            assertThat(f).isNotNull();
        }

        @Test
        @DisplayName("★判驳回 ⇒ 不看这一项（驳回本身已表示不达标，不会造成 fail-open）")
        void shouldSkipWhenRejected() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"),
                    verdict(false, "页面结构不对。", "[]"));
            assertThat(f).isNull();
        }

        @Test
        @DisplayName("非前端任务判通过且未提测试 ⇒ 不标出（本判据只治前端空集）")
        void shouldNotFlagForNonFrontend() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("跑数据", "输出 csv", "out.csv"),
                    verdict(true, "输出文件已产出，行数核对一致。", "[]"));
            assertThat(f).isNull();
        }

        @Test
        @DisplayName("verdict 为 null ⇒ 不校验，不抛异常")
        void shouldTolerateNullVerdict() {
            assertThat(ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"), null)).isNull();
        }

        @Test
        @DisplayName("前端 + 测试维度只出现在 coverage 里 ⇒ 也算已处理（机读清单同样被复核）")
        void shouldAcceptCoverageMention() {
            ReviewVerdictValidator.Finding f = ReviewTestDimensionSignal.check(
                    view("改页面", "能渲染", "src/App.vue"),
                    verdict(true, "页面结构正确。",
                            "[{\"criterionRef\":\"能渲染\",\"status\":\"covered\","
                                    + "\"method\":\"attachment\",\"note\":\"测试维度不适用\"}]"));
            assertThat(f).isNull();
        }
    }
}