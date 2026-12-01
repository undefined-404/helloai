package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 平台连远端的凭证提供者（`GT-7`）——<b>三处共用同一个</b>。
 *
 * <h2>为什么必须是一个 Bean，而不是每处各自读配置</h2>
 * <p>消费方有三个：{@link GitRepoProvisioner#ensureRepo}（clone）、
 * {@link GitLsRemoteBranchLister#listBranchNames}（ls-remote）、{@link GitRemoteGateway#publish}（push）。
 * 若各写一份「读配置 → 拼 provider」，最可能的分叉形态是<b>一处只支持 https token、一处只支持 ssh key</b>，
 * 症状是「clone 能过、push 不过」——而两处看的是同一个配置，排障时会怀疑权限而不是代码。</p>
 *
 * <h2>为什么凭证从环境变量读，而不是从 {@code credential_vault}</h2>
 * <p>{@code credential_vault.credential_type} 的 CHECK 约束目前只允许 {@code API_KEY}
 * （{@code V14}），存 git token 要先扩枚举与约束；而本项的真实需求是「让平台能连私有仓库」，
 * 不是「让 token 可在线轮换」。环境变量引用与既有 {@code PlatformProviderConfigServiceImpl}
 * 的 {@code secretRef} 范式一致，且<b>密钥绝不进 {@code application.yml}</b>（判据：配置里出现
 * {@code ghp_} / {@code gitee_} 形 token 即视为泄漏，本类只接受变量名）。</p>
 *
 * <h2>三条失败口径</h2>
 * <ul>
 *   <li><b>没配凭证 ⇒ 匿名访问，不算错误</b>：公开仓库照常 clone。故本类不抛异常，
 *       返回 {@code null} 让 JGit 走匿名。</li>
 *   <li><b>配了但环境变量为空 ⇒ 报错并点名变量名</b>：这是<b>配置类不可自愈</b>故障，
 *       必须与「网络抖动」区分开——后者该重试，重试一万次也不会让变量出现。
 *       {@code GT-5} 的分级判据依赖这条文案。</li>
 *   <li><b>不猜用户名</b>：默认 {@code oauth2}（GitHub / GitLab 通用），Gitee 需显式配真实用户名。
 *       按 host 猜会得到「token 有效却认证失败」，且错误信息里不会提到用户名。</li>
 * </ul>
 *
 * @see GitProperties#findCredential(String)
 */
@org.springframework.stereotype.Component
public class GitCredentialsProvider {

    private static final Logger log = LoggerFactory.getLogger(GitCredentialsProvider.class);

    private final GitProperties gitProperties;

    /** 系统设置页写入的平台凭证（{@code sys_config} + AES）；yml / 环境变量仍作兜底。 */
    private final GitRepoConfigStore gitRepoConfigStore;

    /** 测试 / 无设置页场景：只走 yml + 环境变量。生产容器只注入下面的 public 构造器。 */
    GitCredentialsProvider(GitProperties gitProperties) {
        this(gitProperties, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitCredentialsProvider(GitProperties gitProperties, GitRepoConfigStore gitRepoConfigStore) {
        this.gitProperties = gitProperties;
        this.gitRepoConfigStore = gitRepoConfigStore;
    }

    /**
     * 凭证解析结果。
     *
     * @param provider JGit 凭证提供者；{@code null} 表示匿名访问（<b>正常情形，不是错误</b>）
     * @param anonymous 是否匿名（显式给出来，避免调用方用 {@code provider == null} 反推）
     * @param description 人可读描述（<b>不含密钥</b>，只含用户名与环境变量名，可直接进日志）
     */
    public record Resolved(CredentialsProvider provider, boolean anonymous, String description) {
    }

    /**
     * 为某个远端地址解析凭证。
     *
     * @param remoteUrl 远端地址
     * @return 解析结果（<b>不抛异常</b>：没配即匿名；配了但变量缺失在
     *         {@link #applyTo} 里降级为「匿名 + 响亮告警」，见该方法注释）
     */
    public Resolved resolve(String remoteUrl) {
        // 设置页凭证优先：DB 非空即视为运维显式配置，不再回退 yml / 环境变量。
        // 白名单与 host 匹配在 store 内判定 —— 不在这一层重复，否则两处规则会分叉。
        GitRepoConfigStore.Credential platform = gitRepoConfigStore == null
                ? null : gitRepoConfigStore.resolveCredential(remoteUrl);
        if (platform != null) {
            return new Resolved(
                    new UsernamePasswordCredentialsProvider(platform.username(), platform.token()),
                    false, "使用系统设置页 Git 凭证, username=" + platform.username());
        }
        GitProperties.Credential credential = gitProperties.findCredential(remoteUrl);
        if (credential == null) {
            return new Resolved(null, true, "未配置凭证，按匿名访问: " + remoteUrl);
        }
        String secretRef = credential.getSecretRef();
        if (secretRef == null || secretRef.isBlank()) {
            // 配了条目却没给引用：等同于没配，但要留痕——否则「我明明加了一条」会变成
            // 「为什么还是匿名」的长期困惑
            log.warn("远端凭证条目未指定 secretRef，按匿名访问: url={}, urlPrefix={}",
                    remoteUrl, credential.getUrlPrefix());
            return new Resolved(null, true, "凭证条目缺 secretRef，按匿名访问");
        }
        String secret = System.getenv(secretRef);
        if (secret == null || secret.isBlank()) {
            // ★不抛异常但必须响亮：这是「配置类不可自愈」故障，重试不会自愈。
            // 抛异常会把「没配」与「配错了」混成一个堆栈，而前者是常态、后者才是故障。
            // 真正的失败会由远端返回的 TransportException 暴露，且本行日志点明了变量名。
            log.error("远端凭证的环境变量为空（该地址的凭证明文未注入），本次按匿名访问——"
                    + "私有仓库会因此报认证失败，且重试不会自愈: url={}, secretRef={}",
                    remoteUrl, secretRef);
            return new Resolved(null, true, "环境变量 " + secretRef + " 为空，按匿名访问");
        }
        String username;
        String password;
        int colon = secret.indexOf(':');
        if (colon > 0) {
            // "username:token" 形态优先：托管方要求真实用户名时（Gitee）用它一次表达两件事
            username = secret.substring(0, colon);
            password = secret.substring(colon + 1);
        } else {
            username = credential.getUsername() == null || credential.getUsername().isBlank()
                    ? "oauth2" : credential.getUsername().trim();
            password = secret;
        }
        if (password.isEmpty()) {
            log.error("远端凭证的密码段为空，本次按匿名访问: url={}, secretRef={}", remoteUrl, secretRef);
            return new Resolved(null, true, "凭证密码段为空，按匿名访问");
        }
        // ★description 绝不含 password：它会进日志
        return new Resolved(new UsernamePasswordCredentialsProvider(username, password), false,
                "使用凭证 secretRef=" + secretRef + ", username=" + username);
    }

    /**
     * 把凭证挂到命令上（clone / ls-remote / push 的<b>唯一挂载点</b>）。
     *
     * <p><b>为什么收口成一个泛型方法</b>：三个命令的 {@code setCredentialsProvider} 签名一致
     * （都继承 {@code TransportCommand}），但调用方各自写一遍就会有一处忘记挂——而忘记挂的症状
     * 恰好是「公开仓库正常、私有仓库失败」，很容易被当成权限问题查很久。</p>
     *
     * @param command   待挂载的 JGit 命令
     * @param remoteUrl 远端地址（用于选凭证）
     * @param <C>       命令类型
     * @param <T>       命令返回值类型
     * @return 传入的同一个 command（便于链式调用）
     */
    public <C extends TransportCommand<C, T>, T> C applyTo(C command, String remoteUrl) {
        return applyTo(command, remoteUrl, null);
    }

    /**
     * 挂载显式凭据（`G-060` 会话级 / 用户自带 token）；{@code override == null} 时回落全局解析。
     *
     * <p>覆盖只对**本次命令**生效，不写回任何全局状态——多会话并发时不会互相串用。</p>
     */
    public <C extends TransportCommand<C, T>, T> C applyTo(C command, String remoteUrl,
                                                           CredentialsProvider override) {
        if (override != null) {
            command.setCredentialsProvider(override);
            log.debug("远端命令凭证挂载: url={}, 使用会话级/用户级凭据", remoteUrl);
            return command;
        }
        Resolved resolved = resolve(remoteUrl);
        if (!resolved.anonymous()) {
            command.setCredentialsProvider(resolved.provider());
        }
        log.debug("远端命令凭证挂载: url={}, {}", remoteUrl, resolved.description());
        return command;
    }

    /**
     * 认证失败是否可从文案辨认（`GT-5` 分级用）。
     *
     * <p><b>为什么不只看异常类型</b>：JGit 的认证失败与传统网络失败都包成
     * {@code TransportException}，类型区分不开；而两者的处置动作完全相反——认证失败要改配置
     * （重试无意义），网络失败该重试。故按文案判，并<b>同时</b>接受「本类自己点名的凭证问题」。</p>
     *
     * <p>副作用提醒：文案判据是<b>脆弱</b>的，但它只用于「给出更好的错误提示」，
     * 不用于决定是否重试——后者以 {@code GT-5} 的分级结论为准。</p>
     */
    public static boolean isAuthenticationFailure(Throwable error) {
        if (error == null) {
            return false;
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof TransportException) {
                String msg = t.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(java.util.Locale.ROOT);
                    if (lower.contains("authentication is required")
                            || lower.contains("not authorized")
                            || lower.contains("401")
                            || lower.contains("403 forbidden")
                            || lower.contains("invalid credentials")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}