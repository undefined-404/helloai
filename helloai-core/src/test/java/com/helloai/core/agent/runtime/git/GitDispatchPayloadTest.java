package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitDispatchPayload} 契约单测（`GT-11` 四项 / `GT-5` 阻塞来源）。
 *
 * <p>本类没有行为，只有<b>语义</b>，所以断言全部围绕「读回来还是不是那一份」与「缺项能不能指名」：
 * 载荷是外部 agent 唯一的 git 语义来源，序列化丢掉一个键的后果是「agent 自己起分支」——
 * 派发是成功的，平台事后才发现找不到产出。</p>
 */
@DisplayName("GitDispatchPayload（GT-11 派发载荷）")
class GitDispatchPayloadTest {

    private static final GitDispatchPayload FULL = new GitDispatchPayload(
            "https://git.example.com/a.git",
            "0123456789abcdef0123456789abcdef01234567",
            "helloai/t7-s11-a1",
            "fresh");

    @Test
    @DisplayName("四项齐全 ⇒ complete=true，missingFields 为空")
    void shouldBeCompleteWhenAllFieldsPresent() {
        assertThat(FULL.complete()).isTrue();
        assertThat(FULL.missingFields()).isEmpty();
    }

    @Test
    @DisplayName("toMap → from 往返不丢字段（键名与任务级声明共用同一组字面量）")
    void shouldRoundTripThroughMap() {
        GitDispatchPayload back = GitDispatchPayload.from(FULL.toMap());

        assertThat(back).isEqualTo(FULL);
        assertThat(FULL.toMap())
                .containsEntry(RepoDeclaration.KEY_REPO_URL, FULL.repoUrl())
                .containsEntry(RepoDeclaration.KEY_BASE_SHA, FULL.baseSha())
                .containsEntry(RepoDeclaration.KEY_BRANCH_NAME, FULL.branchName())
                .containsEntry(RepoDeclaration.KEY_START_FROM, FULL.startFrom());
    }

    @Test
    @DisplayName("★缺项整键省略：不写 null 值（避免读方把「声明了空」当成一种状态）")
    void shouldOmitBlankFieldsInsteadOfWritingNull() {
        GitDispatchPayload partial = new GitDispatchPayload("https://x/a.git", null, "  ", "fresh");

        Map<String, Object> map = partial.toMap();

        assertThat(map).doesNotContainKeys(RepoDeclaration.KEY_BASE_SHA,
                RepoDeclaration.KEY_BRANCH_NAME);
        assertThat(map).containsOnlyKeys(RepoDeclaration.KEY_REPO_URL,
                RepoDeclaration.KEY_START_FROM);
    }

    @Test
    @DisplayName("★missingFields 按声明顺序指名到底缺哪几个（GT-5 阻塞原因直接用它）")
    void shouldNameEveryMissingField() {
        GitDispatchPayload empty = new GitDispatchPayload(null, "", "  ", null);

        assertThat(empty.complete()).isFalse();
        assertThat(empty.missingFields()).containsExactly(
                RepoDeclaration.KEY_REPO_URL,
                RepoDeclaration.KEY_BASE_SHA,
                RepoDeclaration.KEY_BRANCH_NAME,
                RepoDeclaration.KEY_START_FROM);
    }

    @Test
    @DisplayName("只缺一项时只报那一项（不能把「缺 baseSha」说成「缺全部」）")
    void shouldNameOnlyTheMissingOne() {
        GitDispatchPayload onlyBase = new GitDispatchPayload(
                FULL.repoUrl(), null, FULL.branchName(), FULL.startFrom());

        assertThat(onlyBase.missingFields()).containsExactly(RepoDeclaration.KEY_BASE_SHA);
    }

    @Test
    @DisplayName("未派发过（键缺失 / 非 Map / 空 Map）⇒ null，不造一个全空对象")
    void shouldReturnNullWhenAbsent() {
        assertThat(GitDispatchPayload.from(null)).isNull();
        assertThat(GitDispatchPayload.from("not-a-map")).isNull();
        assertThat(GitDispatchPayload.from(Map.of())).isNull();
    }

    @Test
    @DisplayName("值不是字符串标量 ⇒ 视为未声明（不做 String.valueOf 兜底）")
    void shouldTreatNonScalarAsAbsent() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put(RepoDeclaration.KEY_REPO_URL, "https://x/a.git");
        raw.put(RepoDeclaration.KEY_BASE_SHA, Map.of("nested", "object"));

        GitDispatchPayload payload = GitDispatchPayload.from(raw);

        assertThat(payload).isNotNull();
        assertThat(payload.baseSha()).isNull();
        assertThat(payload.missingFields()).containsExactly(
                RepoDeclaration.KEY_BASE_SHA,
                RepoDeclaration.KEY_BRANCH_NAME,
                RepoDeclaration.KEY_START_FROM);
    }

    @Test
    @DisplayName("StartFrom 与字符串互转：continue/fresh 认识，其它一律 null（不猜）")
    void shouldMapStartFromCodes() {
        assertThat(GitDispatchPayload.codeOf(StartFrom.CONTINUE)).isEqualTo("continue");
        assertThat(GitDispatchPayload.codeOf(StartFrom.FRESH)).isEqualTo("fresh");
        assertThat(GitDispatchPayload.parseStartFrom("CONTINUE")).isEqualTo(StartFrom.CONTINUE);
        assertThat(GitDispatchPayload.parseStartFrom("fresh")).isEqualTo(StartFrom.FRESH);
        assertThat(GitDispatchPayload.parseStartFrom("whatever")).isNull();
        assertThat(GitDispatchPayload.parseStartFrom(null)).isNull();
    }

    @Test
    @DisplayName("键名只此一处：gitDispatch")
    void shouldUseSingleContextKey() {
        assertThat(GitDispatchPayload.KEY).isEqualTo("gitDispatch");
    }
}
