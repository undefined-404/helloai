package com.helloai.api.dto.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.helloai.core.agent.runtime.git.RepoDeclaration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 对外契约键 ↔ 内部声明键的<b>防分叉</b>断言（`GT-5`）。
 *
 * <p><b>为什么是这个测试，而不是一个 {@code import}</b>：{@link CreateTaskRequest#ALLOWED_CONTEXT_KEYS}
 * 刻意写字面量而不引用 {@link RepoDeclaration} 的常量——{@code RepoDeclaration} 在
 * {@code core.agent.runtime.git}，属运行时内部类型；DTO 是对外契约层，引用它会把「内部实现换个包名」
 * 变成「对外契约变更」。这个取舍是合理的，但代价是<b>两处字符串可以各改各的、没人拦</b>：
 * 内部把 {@code startFrom} 改名，DTO 白名单仍放行旧键 ⇒ 调用方写"成功"了、派发侧读不到，
 * 而这条链上<b>没有任何一层会报错</b>（白名单只校验键在不在表里，不校验表里那些键还有没有读者）。</p>
 *
 * <p><b>这个类是补上一个既有承诺</b>：{@code CreateTaskRequest} 的 Javadoc 早已写明
 * 「两处字符串一致由 {@code CreateTaskRequestContextKeysTest} 的相等性断言守住」，
 * 但该测试此前<b>全仓不存在</b>——文档声称有守卫、代码里没有，是「写了守卫就算防住了」的典型形态。
 * 现在把承诺兑现成真断言。</p>
 *
 * <p><b>为什么断言「集合相等」而不是「每个键都能在 RepoDeclaration 里找到」</b>：后者在
 * DTO 多放了键（比如误加 {@code gitDispatch}）时仍然绿——而多放一个键正是最危险的越权形态
 * （{@code gitDispatch} 一旦能被伪造，执行方拿到的分支名与基线就不再由平台算出）。
 * 集合相等同时挡住「少了」和「多了」两个方向。</p>
 */
class CreateTaskRequestContextKeysTest {

    @Test
    @DisplayName("白名单四键与 RepoDeclaration 的键常量集合完全一致（双向，不多不少）")
    void allowedKeysMatchRepoDeclaration() {
        List<String> declared = List.of(
                RepoDeclaration.KEY_REPO_URL,
                RepoDeclaration.KEY_BASE_SHA,
                RepoDeclaration.KEY_BRANCH_NAME,
                RepoDeclaration.KEY_START_FROM);

        // 双向集合相等：少了 ⇒ 调用方写不进来（git 任务永远缺声明）；
        // 多了 ⇒ 有人能写进一个没有读者的键，或伪造平台算出来的派发载荷。
        assertThat(CreateTaskRequest.ALLOWED_CONTEXT_KEYS)
                .as("DTO 白名单与 RepoDeclaration 键常量已分叉——改一处必须同批改另一处")
                .containsExactlyInAnyOrderElementsOf(declared);
    }

    @Test
    @DisplayName("白名单不包含 gitDispatch（平台算出来的载荷，调用方伪造即跳过分支计算）")
    void allowedKeysExcludePlatformComputedPayload() {
        // 这条单独立出来而不是并进上一条：上一条保证「与 RepoDeclaration 一致」，
        // 若将来有人把 gitDispatch 加进 RepoDeclaration 的键常量族，上一条会跟着变绿，
        // 而这条禁令与「谁定义了哪些键」无关，是**权限**判据。
        assertThat(CreateTaskRequest.ALLOWED_CONTEXT_KEYS)
                .as("gitDispatch 是平台算出来的派发载荷，绝不能被调用方写")
                .doesNotContain("gitDispatch");
    }
}