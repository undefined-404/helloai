package com.helloai.core.agent.runtime.git;

import java.util.regex.Pattern;

/**
 * 沙箱内「禁止直接执行 git」的统一判据（验收机与内部执行工具共用）。
 *
 * <p><b>为什么要有这一层</b>：Git 语义的写操作（分支 / 提交 / 合并 / 推送）只能由平台侧 JGit
 * 完成，执行者只改文件；一旦沙箱内直接跑 git，既会与平台抢 {@code index.lock} / 改写 ref，
 * 也容易把「提交 / 推送」误当成模型可自行决定的行为。该判据只是<b>工具层护栏</b>，不是
 * 强隔离边界——真正的远端防线仍是「沙箱无平台凭据 + egress 白名单 + 平台唯一发布链」。</p>
 *
 * <p>匹配命令行中的独立 {@code git} 调用（含 {@code /usr/bin/git} 这类带路径形态），
 * 不匹配 {@code gitlab} / {@code git-module} 等词片段。</p>
 */
public final class GitInvocationGuard {

    private static final Pattern GIT_INVOCATION =
            Pattern.compile("(^|[\\s;&|()])(?:\\S*/)?git(?:\\s|$)", Pattern.MULTILINE);

    private GitInvocationGuard() {
    }

    /**
     * 命令是否包含直接调用 git 的片段。
     *
     * @param command 待执行命令（可空）
     * @return 命中返回 true；空命令返回 false（由沙箱层按空命令失败）
     */
    public static boolean contains(String command) {
        return command != null && !command.isBlank() && GIT_INVOCATION.matcher(command).find();
    }
}
