package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Ref;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@link RemoteBranchLister} 的 JGit 实现（`GT-11`）：{@code ls-remote} 只读列分支。
 *
 * <p><b>为什么用 {@code ls-remote} 而不是读本地 {@code refs/remotes/origin/*}</b>：remote-tracking
 * ref 是<b>上一次 fetch 的缓存</b>，外部 agent 建在远端的分支在平台 fetch 之前根本不在本地。
 * 用缓存算序号＝用过期数据算一个不可重算的编号。</p>
 *
 * <p><b>只取 heads</b>：{@code setHeads(true)} + {@code setTags(false)}——tag 不参与序号推导，
 * 而 {@code ls-remote} 默认会把 tag 也列出来（含 {@code ^{}} 剥皮行），不过滤会让解析更难读。</p>
 *
 * <p><b>认证（`GT-7` 已补齐）</b>：凭证经 {@link GitCredentialsProvider} 挂载，与
 * {@code GitRepoProvisioner#clone} / {@code GitRemotePublisher#publish} <b>共用同一个</b>提供者。
 * 此前本类为匿名访问，类注释把缺口推给了 `GT-7`——现在三处同源，不会出现
 * 「clone 能过、ls-remote 不过」这类分叉。</p>
 */
@Component
public class GitLsRemoteBranchLister implements RemoteBranchLister {

    private static final Logger log = LoggerFactory.getLogger(GitLsRemoteBranchLister.class);

    private static final String REFS_HEADS = "refs/heads/";

    private final GitCredentialsProvider credentialsProvider;

    public GitLsRemoteBranchLister(GitCredentialsProvider credentialsProvider) {
        this.credentialsProvider = credentialsProvider;
    }

    @Override
    public Set<String> listBranchNames(String remoteUrl) throws RemoteListException {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            throw new RemoteListException("远端地址为空——调用方应先判断「有没有配远端」，而不是把空串传进来");
        }
        try {
            Collection<Ref> refs = credentialsProvider.applyTo(
                            Git.lsRemoteRepository()
                                    .setRemote(remoteUrl)
                                    .setHeads(true)
                                    .setTags(false),
                            remoteUrl)
                    .call();
            Set<String> names = new TreeSet<>();
            for (Ref ref : refs) {
                String full = ref.getName();
                if (full != null && full.startsWith(REFS_HEADS)) {
                    names.add(full.substring(REFS_HEADS.length()));
                }
            }
            log.debug("ls-remote 分支数: url={}, count={}", remoteUrl, names.size());
            return names;
        } catch (GitAPIException e) {
            // 不返回空集：空集会让序号重号且静默覆盖别人的提交（见 RemoteListException 注释）
            throw new RemoteListException(describeFailure(remoteUrl, e), e);
        }
    }

    /** 认证失败要点名「凭证」（与 `GitRepoProvisioner` 同一条口径，见那里的长注释）。 */
    private String describeFailure(String remoteUrl, GitAPIException e) {
        if (GitCredentialsProvider.isAuthenticationFailure(e)) {
            return "列远端分支失败（凭证问题，重试不会自愈）: " + remoteUrl
                    + "；请核对 helloai.git.credentials 里该地址的条目与环境变量；"
                    + "原始错误: " + e.getMessage();
        }
        return "列远端分支失败: " + remoteUrl + ", cause=" + e.getMessage();
    }
}
