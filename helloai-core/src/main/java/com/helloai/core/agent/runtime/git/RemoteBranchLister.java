package com.helloai.core.agent.runtime.git;

import java.util.Set;

/**
 * 远端分支列表通道（`GT-11`）——序号推导的<b>远端一侧</b>输入。
 *
 * <h2>为什么序号必须看远端</h2>
 * <p>{@code a{n}} 的 {@code n} 是「该子任务第几次执行」。只看本地会重号：外部 agent 的分支
 * <b>直接建在远端</b>，平台本地从未见过——本地 max=1 时算出 {@code a2}，而远端早有 {@code a2}
 * （另一个 agent 建的），于是两条不同的执行挤在同一个 ref 下，产出互相覆盖，而<b>没有任何报错</b>。
 * 反过来只看远端也不够：内部 LLM 的分支在发布（`GT-12`）之前只存在于本地。</p>
 *
 * <h2>为什么要抽成接口</h2>
 * <p>这层是网络 IO，序列推导是纯逻辑。拆开后「本地只有 a1、远端只有 a2 ⇒ 必须算 a3」这条
 * 关键判据可以在单测里用假实现钉住，不需要真连一台 git 服务器。</p>
 */
public interface RemoteBranchLister {

    /**
     * 列出远端所有分支的<b>短名</b>（不含 {@code refs/heads/}）。
     *
     * @param remoteUrl 远端地址（HTTPS / SSH 皆可；认证由实现侧决定）
     * @return 分支短名集合；远端没有分支时返回空集，<b>不返回 {@code null}</b>
     * @throws RemoteListException 拉不到列表（网络不可达 / 认证失败 / 不是 git 仓库）
     */
    Set<String> listBranchNames(String remoteUrl) throws RemoteListException;

    /**
     * 带显式凭据覆盖的分支列表（`G-060` 会话级/用户凭据用）。
     *
     * <p>默认实现忽略覆盖、走原通道（假实现/无网络实现不需要感知凭据）。</p>
     */
    default Set<String> listBranchNames(String remoteUrl,
                                        org.eclipse.jgit.transport.CredentialsProvider override)
            throws RemoteListException {
        return listBranchNames(remoteUrl);
    }

    /**
     * 远端列表不可用。
     *
     * <p><b>为什么是异常而不是「当作空集」</b>：当作空集意味着序号可能重号，而重号会静默覆盖
     * 另一个执行者的提交——这类损坏不可逆，且事后只能靠人读 diff 才发现。宁可这一轮建不出分支
     * （调用方置 {@code BLOCKED} 带原因），也不要建一条错号的分支。故本异常<b>必须向上抛</b>，
     * 不允许在实现里吞掉。</p>
     */
    class RemoteListException extends Exception {

        private static final long serialVersionUID = 1L;

        public RemoteListException(String message) {
            super(message);
        }

        public RemoteListException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
