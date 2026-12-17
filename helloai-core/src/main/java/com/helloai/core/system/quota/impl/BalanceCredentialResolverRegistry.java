package com.helloai.core.system.quota.impl;

import com.helloai.core.system.quota.BalanceCredentialResolver;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 凭证来源注册表：按 provider key 路由到对应 resolver。
 *
 * <p>deepseek / moonshot / minimax / xiaomi / dashscope 等 LLM 供应商 → {@link PlatformApiKeyResolver}
 * （平台级 Key，默认路由：任何未显式映射的 provider 都走它，新增供应商不再需要改这张表）；
 * bocha → {@link WebSearchApiKeyResolver}（联网搜索 Key，唯一显式映射）。
 * 两个 resolver 都经 {@code system.port} 取数，不反向依赖 agent / planner。</p>
 */
@Component
public class BalanceCredentialResolverRegistry {

    private final Map<String, BalanceCredentialResolver> byKey;
    private final PlatformApiKeyResolver platformApiKeyResolver;

    public BalanceCredentialResolverRegistry(
            PlatformApiKeyResolver platformApiKeyResolver,
            WebSearchApiKeyResolver webSearchApiKeyResolver) {
        this.platformApiKeyResolver = platformApiKeyResolver;
        this.byKey = Map.of(
                "bocha", webSearchApiKeyResolver
        );
    }

    /** 取 provider 对应的明文 key；provider 未知/无凭据返回空。 */
    public Optional<String> resolve(String providerKey) {
        BalanceCredentialResolver resolver = byKey.get(providerKey);
        // 未显式映射（bocha 以外）→ 平台级 LLM API Key 路由。unknown provider 由 resolver 返回空，
        // 不会因为「默认走平台」而凭空多出凭据。
        if (resolver == null) {
            resolver = platformApiKeyResolver;
        }
        return resolver.resolve(providerKey);
    }
}
