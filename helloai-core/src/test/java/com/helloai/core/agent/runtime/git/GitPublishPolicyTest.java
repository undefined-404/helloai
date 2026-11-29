package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布侧 ref 白名单单测（`GT-12B`）。
 *
 * <p><b>为什么这条判据必须单独存在</b>：`GT-12B` 的静态守卫只能证明「代码里没写
 * {@code setForceUpdate(true)}」，证不了「传进来要推的名字对不对」。若只靠
 * {@link BranchNaming} 拼名字时小心，一次从库/配置读来的分支名就能推上 {@code master}，
 * 而且<b>不会报错</b>。本类就是那第二道闸。</p>
 *
 * <p><b>反例优先</b>：一半以上的用例在断言「不该放行的被拦住」（{@code master}、嵌套形态、
 * 打回 tag 名前缀等），因为放行一个错误名字的代价（越权推主干）远大于拦住一个正确名字
 * （报错可见）。这正是判据 35 的用法：反例要落在你要禁的那条路径上。</p>
 */
@DisplayName("发布 ref 白名单（GT-12B）")
class GitPublishPolicyTest {

    @Nested
    @DisplayName("放行：两层平台分支")
    class Allowed {

        @Test
        @DisplayName("任务汇总分支可发布")
        void taskBranchIsPublishable() {
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t123")).isTrue();
            assertThat(GitPublishPolicy.isTaskBranch("helloai/t123")).isTrue();
            assertThat(GitPublishPolicy.isExecutorBranch("helloai/t123")).isFalse();
        }

        @Test
        @DisplayName("执行者分支可发布（平台代内部 LLM 提交时写的就是这一层）")
        void executorBranchIsPublishable() {
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t123-s456-a1")).isTrue();
            assertThat(GitPublishPolicy.isExecutorBranch("helloai/t123-s456-a1")).isTrue();
            assertThat(GitPublishPolicy.isTaskBranch("helloai/t123-s456-a1")).isFalse();
        }

        @Test
        @DisplayName("大数字 id 与多位序号也合法")
        void largeIdsAreFine() {
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t9100000000000000001-s2-a10")).isTrue();
        }
    }

    @Nested
    @DisplayName("拒绝：越权与非法形态")
    class Rejected {

        @Test
        @DisplayName("master 一律拒绝（平台永不推主干）")
        void masterIsRejected() {
            assertThat(GitPublishPolicy.isPublishableRef("master")).isFalse();
            assertThat(GitPublishPolicy.isPublishableRef("main")).isFalse();
        }

        @Test
        @DisplayName("嵌套形态拒绝（ref D/F 冲突，research §7.6.2）")
        void nestedFormIsRejected() {
            // 这正是不许写 helloai/t1/sub 的原因：父段一旦是分支名，其下永不能再建子段
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t1/sub")).isFalse();
        }

        @Test
        @DisplayName("带 # 的名字拒绝（URL fragment 截断，原方案 #1-llm-deepseek 的坑）")
        void hashIsRejected() {
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t123-s456-a1#deepseek")).isFalse();
        }

        @Test
        @DisplayName("字母后缀 / 空 / null 拒绝")
        void malformedIsRejected() {
            assertThat(GitPublishPolicy.isPublishableRef("helloai/t123-foo")).isFalse();
            assertThat(GitPublishPolicy.isPublishableRef("helloai/")).isFalse();
            assertThat(GitPublishPolicy.isPublishableRef("")).isFalse();
            assertThat(GitPublishPolicy.isPublishableRef(null)).isFalse();
        }

        @Test
        @DisplayName("打回 tag 名不是分支名，不得被当成可发布 ref")
        void rejectedTagIsNotBranch() {
            // rejectedTag() 产出的是 tag 命名空间下的名字，混进分支发布会建出一条奇怪的分支
            assertThat(GitPublishPolicy.isPublishableRef(
                    BranchNaming.rejectedTag("helloai/t123-s456-a1"))).isFalse();
        }

        @Test
        @DisplayName("白名单与 BranchNaming 逐字一致（不另写正则）")
        void policyDelegatesToBranchNaming() {
            for (String name : new String[]{
                    "helloai/t1", "helloai/t1-s1-a1", "master", "helloai/t1/sub",
                    "helloai/t1-s1", "helloai/t1-a1", "helloai/t1-s1-a1-extra"}) {
                assertThat(GitPublishPolicy.isPublishableRef(name))
                        .as("策略与命名契约必须同源: %s", name)
                        .isEqualTo(BranchNaming.isValid(name));
            }
        }
    }
}