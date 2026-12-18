package com.helloai.core.agent.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.service.LlmProviderCatalogService;
import com.helloai.core.agent.service.LlmProviderCatalogService.ProviderPreset;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.common.config.AgentExecutionProperties;
import com.helloai.core.agent.chat.provider.LlmProviderChatClientFactoryRegistry;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import com.helloai.core.system.service.LlmProviderQueryService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 厂商预设目录单测（LP-8）。
 *
 * <p>用真实 {@code provider-preset.json}（classpath 资源）+ 真实 {@link ObjectMapper} 构造
 * {@link LlmProviderCatalogServiceImpl} 并触发包内 {@code loadPresets()}，验证预设单源装载：
 * 数量 / seeded 归属 / discoverable 自洽 / baseUrl 不含 {@code /v1} / providerCode 归一，
 * 以及 {@code listPresets}/{@code presetDefaultModel} 的查询语义。</p>
 *
 * <p><b>单测为什么用真实 json 而非 mock</b>：预设目录是全仓「厂商默认配置」单源，
 * 结构字段若与主代码失配会在启动期抛异常（@PostConstruct fail-fast），但更早的
 * 隐性偏移（字段语义 / seeded / discoverable / baseUrl 后缀）需要真实装载才能暴露。
 * 守卫脚本 {@code verify-provider-catalog-parity.sh} 覆盖前后端镜像比对，
 * 本测试覆盖「json ↔ Java record」的结构一致。</p>
 */
@DisplayName("LlmProviderCatalogServiceImpl 厂商预设目录")
class LlmProviderCatalogPresetTest {

    private static LlmProviderCatalogServiceImpl service;

    @BeforeAll
    static void setUp() {
        service = new LlmProviderCatalogServiceImpl(
                mock(LlmProviderQueryService.class),
                mock(AgentExecutionProperties.class),
                mock(LlmProviderChatClientFactoryRegistry.class),
                mock(PlatformProviderConfigService.class),
                mock(LlmProviderModelQueryService.class),
                new ObjectMapper());
        service.loadPresets();
    }

    private static List<ProviderPreset> presets() {
        return service.listPresets();
    }

    private static ProviderPreset byCode(String code) {
        return presets().stream().filter(p -> p.providerCode().equals(code)).findFirst().orElseThrow();
    }

    @Nested
    @DisplayName("provider-preset.json 装载")
    class Loading {

        @Test
        @DisplayName("每个 providerCode 全局唯一，不重复")
        void shouldHaveUniqueProviderCodes() {
            List<String> codes = presets().stream().map(ProviderPreset::providerCode).toList();
            assertThat(codes).doesNotHaveDuplicates();
        }

        @Test
        @DisplayName("listPresets 返回的字段均非空，monogram/brandColor/tagline 有值")
        void shouldCarryFullDisplayMetadata() {
            assertThat(presets()).isNotEmpty();
            assertThat(presets()).allSatisfy(p -> {
                assertThat(p.providerCode()).isNotBlank();
                assertThat(p.providerName()).isNotBlank();
                assertThat(p.monogram()).isNotBlank();
                assertThat(p.brandColor()).isNotBlank();
                assertThat(p.tagline()).isNotBlank();
                assertThat(p.apiKeyUrl()).isNotBlank();
                assertThat(p.modelDocsUrl()).as("模型文档链接: %s", p.providerCode()).startsWith("https://");
            });
        }

        @Test
        @DisplayName("seeded 归属：内置 9 家 = true、发现驱动（小米）= false")
        void shouldMarkSeededOnlyForBuiltin() {
            assertThat(byCode("deepseek").seeded()).isTrue();
            assertThat(byCode("xiaomi").seeded()).isFalse();
            long seededCount = presets().stream().filter(ProviderPreset::seeded).count();
            assertThat(seededCount).isEqualTo(9);
        }

        @Test
        @DisplayName("discoverable 兼容字段：OPENAI 协议预设仍标 true，Anthropic 等可由 UI 尝试并转手工兜底")
        void shouldBeDiscoverableOnlyForOpenAiCompatible() {
            for (ProviderPreset p : presets()) {
                if ("OPENAI_COMPATIBLE".equals(p.protocolType())) {
                    assertThat(p.discoverable())
                            .as("OpenAI 兼容预设默认可发现: %s", p.providerCode()).isTrue();
                }
            }
        }

        @Test
        @DisplayName("baseUrl 均不含 /v1 后缀（OpenAI 兼容端点由主代码拼接）")
        void shouldNotEmbedVersionSuffixInBaseUrl() {
            assertThat(presets()).allSatisfy(p ->
                    assertThat(p.baseUrl()).doesNotEndWith("/v1"));
        }

        @Test
        @DisplayName("defaultModel / catalogId 均非空，为归属锚点")
        void shouldCarryDefaultModelAndCatalogId() {
            assertThat(presets()).allSatisfy(p -> {
                assertThat(p.defaultModel()).isNotBlank();
                assertThat(p.catalogId()).isNotBlank();
            });
        }
    }

    @Nested
    @DisplayName("presetDefaultModel 查询")
    class DefaultModelLookup {

        @Test
        @DisplayName("按 providerCode 命中返回预设默认模型")
        void shouldResolveByProviderCode() {
            assertThat(service.presetDefaultModel("deepseek")).isEqualTo("deepseek-flash");
        }

        @Test
        @DisplayName("大小写不敏感命中")
        void shouldMatchCaseInsensitive() {
            assertThat(service.presetDefaultModel("DeepSeek")).isEqualTo("deepseek-flash");
        }

        @Test
        @DisplayName("未命中 / null 返回 null，不抛错")
        void shouldReturnNullWhenMiss() {
            assertThat(service.presetDefaultModel("no-such-provider")).isNull();
            assertThat(service.presetDefaultModel(null)).isNull();
            assertThat(service.presetDefaultModel("  ")).isNull();
        }
    }
}
