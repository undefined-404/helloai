package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.annotation.SaMode;
import com.helloai.api.dto.admin.CreateLlmProviderRequest;
import com.helloai.api.dto.admin.LlmProviderApiKeyBatchResponse;
import com.helloai.api.dto.admin.LlmProviderApiKeyChangeResponse;
import com.helloai.api.dto.admin.LlmProviderApiKeyItemResponse;
import com.helloai.api.dto.admin.LlmProviderApiKeyResponse;
import com.helloai.api.dto.admin.LlmProviderModelResponse;
import com.helloai.api.dto.admin.LlmProviderPresetResponse;
import com.helloai.api.dto.admin.LlmProviderResponse;
import com.helloai.api.dto.admin.UpdateLlmProviderRequest;
import com.helloai.common.base.R;
import com.helloai.core.agent.SkillCapabilityRequirements;
import com.helloai.core.agent.dto.ApiKeyBatchSaveOutcome;
import com.helloai.core.agent.dto.ApiKeySaveOutcome;
import com.helloai.core.agent.dto.DiscoveredModel;
import com.helloai.core.agent.service.LlmProviderCatalogService;
import com.helloai.core.agent.service.LlmProviderKeyVerifyService;
import com.helloai.core.agent.service.LlmProviderModelDiscoveryService;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.system.entity.LlmProvider;
import com.helloai.core.system.entity.LlmProviderModel;
import com.helloai.core.system.dto.DiscoveredTokenLimits;
import com.helloai.core.system.port.ModelCapabilities;
import com.helloai.core.system.port.PlatformApiKeyChange;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import com.helloai.core.system.service.LlmProviderModelService;
import com.helloai.core.system.service.LlmProviderQueryService;
import com.helloai.core.system.service.LlmProviderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 平台级 LLM Provider 动态管理（方案B）。
 *
 * <p>CRUD 端点列表：</p>
 * <ul>
 *   <li>GET    /api/admin/llm-providers/list           列表（含禁用）</li>
 *   <li>GET    /api/admin/llm-providers/getById/{id}   详情</li>
 *   <li>POST   /api/admin/llm-providers               新增</li>
 *   <li>PUT    /api/admin/llm-providers/updateById/{id} 修改（局部更新）</li>
 *   <li>DELETE /api/admin/llm-providers/deleteById/{id} 删除（内置不可）</li>
 *   <li>PUT    /api/admin/llm-providers/toggleById/{id} 启用 / 禁用</li>
 *   <li>PUT    /api/admin/llm-providers/saveApiKeyById/{id}  写入 API Key（`G-064` 单行覆盖当前 Key）</li>
 *   <li>PUT    /api/admin/llm-providers/saveApiKeysById/{id} 批量粘贴多把（`G-064` 以最后一把为准）</li>
 *   <li>GET    /api/admin/llm-providers/listApiKeysByProviderId/{id}  Key 列表（正常只有当前一把）</li>
 *   <li>DELETE /api/admin/llm-providers/deleteApiKeyByProviderIdAndCredentialId/{id}/{credentialId}     删除（`G-064`，软删）</li>
 *   <li>POST   /api/admin/llm-providers/verifyApiKeyById/{id} 验证 API Key（最小请求探测）</li>
 *   <li>GET    /api/admin/llm-providers/listModelsByProviderId/{id}           模型列表（含禁用）</li>
 *   <li>POST   /api/admin/llm-providers/addModelByProviderId/{id}               添加模型</li>
 *   <li>PUT    /api/admin/llm-providers/saveAllModelsByProviderId/{id}       批量保存模型配置</li>
 *   <li>DELETE /api/admin/llm-providers/deleteModelByProviderIdAndName/{providerId}/{modelName} 删除模型</li>
 *   <li>PUT    /api/admin/llm-providers/toggleModelByProviderIdAndName/{providerId}/{modelName} 启用/禁用模型</li>
 *   <li>PUT    /api/admin/llm-providers/setDefaultModelByProviderIdAndName/{providerId}/{modelName} 设为默认模型</li>
 * </ul>
 *
 * <p>与 {@link AdminProviderConfigController}（旧 /api/admin/platform/providers）共存，
 * 前端 Settings.vue 优先使用本套端点；旧端点保留用于兼容既有脚本。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/llm-providers")
@RequiredArgsConstructor
public class AdminLlmProviderController {

    private final LlmProviderService providerService;
    private final LlmProviderQueryService queryService;
    private final PlatformProviderConfigService platformProviderConfigService;
    private final LlmProviderKeyVerifyService llmProviderKeyVerifyService;
    private final LlmProviderModelService llmProviderModelService;
    private final LlmProviderModelQueryService llmProviderModelQueryService;
    private final LlmProviderModelDiscoveryService llmProviderModelDiscoveryService;
    private final LlmProviderCatalogService llmProviderCatalogService;

    @SaCheckPermission("llm-provider:view")
    @GetMapping("/list")
    public R<List<LlmProviderResponse>> list() {
        List<LlmProviderResponse> items = queryService.listAll().stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
        return R.ok(items);
    }

    @SaCheckPermission("llm-provider:view")
    @GetMapping("/getById/{id}")
    public R<LlmProviderResponse> getById(@PathVariable("id") Long id) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        return R.ok(toResponse(p));
    }

    @SaCheckPermission("llm-provider:add")
    @PostMapping
    public R<LlmProviderResponse> create(@RequestBody @Valid CreateLlmProviderRequest req) {
        LlmProvider entity = new LlmProvider();
        entity.setProviderCode(req.getProviderCode().toLowerCase(Locale.ROOT));
        entity.setProviderName(req.getProviderName());
        entity.setProtocolType(req.getProtocolType().toUpperCase(Locale.ROOT));
        entity.setBaseUrl(req.getBaseUrl());
        entity.setDefaultModel(req.getDefaultModel());
        entity.setEnabled(req.getEnabled() != null ? req.getEnabled() : 1);
        entity.setBuiltin(0);
        entity.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 100);
        // 计费类型：前端"添加模型"弹窗类型字段；不传由 Service 兜底 API_KEY
        entity.setBillingType(req.getBillingType());
        entity.setExtraConfig(req.getExtraConfig());
        LlmProvider saved = providerService.create(entity);
        log.info("管理员创建 LLM Provider: code={}, name={}",
                saved.getProviderCode(), saved.getProviderName());
        return R.ok(toResponse(saved));
    }

    @SaCheckPermission("llm-provider:edit")
    @PutMapping("/updateById/{id}")
    public R<Void> updateById(@PathVariable("id") Long id,
                              @RequestBody @Valid UpdateLlmProviderRequest req) {
        LlmProvider patch = new LlmProvider();
        if (req.getProviderName() != null) patch.setProviderName(req.getProviderName());
        if (req.getProtocolType() != null) {
            patch.setProtocolType(req.getProtocolType().toUpperCase(Locale.ROOT));
        }
        if (req.getBaseUrl() != null) patch.setBaseUrl(req.getBaseUrl());
        if (req.getDefaultModel() != null) patch.setDefaultModel(req.getDefaultModel());
        if (req.getEnabled() != null) patch.setEnabled(req.getEnabled());
        if (req.getSortOrder() != null) patch.setSortOrder(req.getSortOrder());
        if (req.getExtraConfig() != null) patch.setExtraConfig(req.getExtraConfig());
        if (req.getBillingType() != null) patch.setBillingType(req.getBillingType());
        providerService.update(id, patch);
        return R.ok();
    }

    @SaCheckPermission("llm-provider:delete")
    @DeleteMapping("/deleteById/{id}")
    public R<Void> deleteById(@PathVariable("id") Long id) {
        providerService.deleteById(id);
        return R.ok();
    }

    @SaCheckPermission("llm-provider:edit")
    @PutMapping("/toggleById/{id}")
    public R<Void> toggleById(@PathVariable("id") Long id) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        int newEnabled = Integer.valueOf(1).equals(p.getEnabled()) ? 0 : 1;
        LlmProvider patch = new LlmProvider();
        patch.setEnabled(newEnabled);
        providerService.update(id, patch);
        return R.ok();
    }

    /**
     * 写入（覆盖）平台级 API Key——key 走 credential_vault（PLATFORM 级 AES-GCM 加密）。
     *
     * <p>请求体为纯字符串（apiKey 明文），使用 {@link String} 直接接收避免 Jackson 把数字等
     * 误识别为 JSON 节点。空值返回 400。</p>
     *
     * <p>`G-064` 单行覆盖：同一 provider 永远只有一条 ACTIVE；保存任意一把（包括重复保存同一把）
     * 都原地覆盖当前行，不累积历史行。响应含 Key 指纹（不暴露明文）。</p>
     */
    @SaCheckPermission("llm-provider:key")
    @PutMapping("/saveApiKeyById/{id}")
    public R<LlmProviderApiKeyResponse> saveApiKey(@PathVariable("id") Long id, @RequestBody String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return R.fail("apiKey 不能为空");
        }
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        ApiKeySaveOutcome outcome = platformProviderConfigService.saveApiKey(p.getProviderCode(), apiKey);
        log.info("管理员配置平台级 API Key: id={}, provider={}, fingerprint={}",
                id, p.getProviderCode(), outcome.fingerprint());
        return R.ok(LlmProviderApiKeyResponse.from(outcome));
    }

    /**
     * **批量粘贴**平台级 API Key：一次粘贴多把（换行 / 逗号 / 分号 / 空格分隔）。
     *
     * <p>`G-064` 单行模型：拆分后**只取最后一把**覆盖当前 Key，其余忽略（多把并存已退役）。
     * 请求体是纯字符串，空值返回 400。</p>
     */
    @SaCheckPermission("llm-provider:key")
    @PutMapping("/saveApiKeysById/{id}")
    public R<LlmProviderApiKeyBatchResponse> saveApiKeys(@PathVariable("id") Long id,
                                                         @RequestBody String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return R.fail("apiKey 不能为空");
        }
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        ApiKeyBatchSaveOutcome outcome =
                platformProviderConfigService.saveApiKeys(p.getProviderCode(), rawText);
        log.info("管理员批量配置平台级 API Key（取最后一把）: id={}, provider={}, parsed={}, fingerprint={}",
                id, p.getProviderCode(), outcome.parsed(), outcome.fingerprint());
        return R.ok(LlmProviderApiKeyBatchResponse.from(outcome));
    }

    // ══════════════════════════════════════════════════════════════
    //  平台级 Key 管理（`G-064` 单行覆盖模型：只保留列表与删除）
    // ══════════════════════════════════════════════════════════════

    /**
     * 列出该 Provider 的平台级 API Key（正常只有当前生效的一把，不含密文）。
     *
     * <p>只读端点，故复用 {@code llm-provider:view} 权限，与 {@code /list} 同级。</p>
     */
    @SaCheckPermission("llm-provider:view")
    @GetMapping("/listApiKeysByProviderId/{id}")
    public R<List<LlmProviderApiKeyItemResponse>> listApiKeys(@PathVariable("id") Long id) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        List<LlmProviderApiKeyItemResponse> items = platformProviderConfigService
                .listApiKeys(p.getProviderCode())
                .stream()
                .map(LlmProviderApiKeyItemResponse::from)
                .collect(Collectors.toList());
        return R.ok(items);
    }

    /**
     * 删除（软删）平台级 Key：清空该 Provider 的唯一生效 Key，可重新保存一把。
     *
     * <p>软删保留行以备审计追溯（{@code credential_audit_log} 仍有指向它的记录）。</p>
     */
    @SaCheckPermission("llm-provider:key")
    @DeleteMapping("/deleteApiKeyByProviderIdAndCredentialId/{id}/{credentialId}")
    public R<LlmProviderApiKeyChangeResponse> deleteApiKey(
            @PathVariable("id") Long id,
            @PathVariable("credentialId") Long credentialId) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        PlatformApiKeyChange change =
                platformProviderConfigService.deleteApiKey(p.getProviderCode(), credentialId);
        log.info("管理员删除平台级 API Key: id={}, provider={}, credentialId={}, previousActiveId={}",
                id, p.getProviderCode(), credentialId, change.previousActiveId());
        return R.ok(LlmProviderApiKeyChangeResponse.from(change));
    }

    /**
     * 验证 Provider 平台级 API Key：以最小请求（max_tokens=1）直探 Provider 端点。
     *
     * <p>返回 {@code success / message / model / elapsedMs}；验证失败不抛异常，
     * success=false + 可读 message，前端直接展示。</p>
     */
    @SaCheckPermission("llm-provider:key")
    @PostMapping("/verifyApiKeyById/{id}")
    public R<Map<String, Object>> verifyApiKey(@PathVariable("id") Long id) {
        return R.ok(llmProviderKeyVerifyService.verifyById(id));
    }

    /**
     * `G-061/LP-1` 发现 Provider 的候选模型（`GET {baseUrl}/v1/models`）。
     *
     * <p>前置：provider 存在且 {@code OPENAI_COMPATIBLE}（ANTHROPIC 无 `/v1/models` 等价物）、
     * Base URL 已配、API Key 已配。返回候选清单<b>仅展示、不落库</b>（D1 勾选后才入库）。
     * 权限复用 {@code listModelsByProviderId} 同级 {@code llm-provider:view}。</p>
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:view")
    @PostMapping("/discoverModels/{id}")
    public R<List<DiscoveredModel>> discoverModels(@PathVariable("id") Long id) {
        return R.ok(llmProviderModelDiscoveryService.discoverModels(id));
    }

    /**
     * `LP-6` 厂商预设目录（「添加模型」弹窗第一步 - 厂商九宫格）。
     *
     * <p>{@code provider-preset.json} 单源只读下发：协议 / 默认 baseUrl / 默认模型（hint）/
     * 展示元数据（monogram/brandColor/tagline）。不落库。权限复用 {@code llm-provider:view}。</p>
     */
    @SaCheckPermission("llm-provider:view")
    @GetMapping("/presets")
    public R<List<LlmProviderPresetResponse>> presets() {
        return R.ok(llmProviderCatalogService.listPresets().stream()
                .map(LlmProviderPresetResponse::from)
                .collect(Collectors.toList()));
    }

    // ══════════════════════════════════════════════════════════════
    //  模型管理端点
    // ══════════════════════════════════════════════════════════════
    //
    //  ★角色闸写法的坑（2026-12-18 实测踩中）：
    //    `@SaCheckRole({"SUPER_ADMIN", "ADMIN"})` **不是「二选一」**——Sa-Token 的
    //    `SaCheckRole#mode()` 默认值是 `SaMode.AND`，多值数组 = 「必须同时具备全部角色」。
    //    仓库里 admin 账号只挂 SUPER_ADMIN（无 ADMIN 角色账号），AND 判定先过 SUPER_ADMIN、
    //    再卡在 ADMIN ⇒ 抛 `NotRoleException: 无此角色：ADMIN`，模型管理 7 个端点对任何账号全部不可达
    //    （平台配置页打开模型列表即报错）。口径见 `V176__llm_model_admin_permissions.sql`
    //    （ADMIN 可进 LLM 供应商/模型管理）。
    //    ⇒ 语义必须是「SUPER_ADMIN 或 ADMIN」时**必须显式写 `mode = SaMode.OR`**；
    //      单值注解（`@SaCheckPermission("llm-provider:view")`）不受影响。
    //    回归防护见 `AdminLlmProviderModelPermissionTest`：断言里锁住 mode，防止再被改回默认 AND。

    /**
     * 查询 Provider 的模型列表（含禁用）。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:view")
    @GetMapping("/listModelsByProviderId/{id}")
    public R<List<LlmProviderModelResponse>> listModels(@PathVariable("id") Long id) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        List<LlmProviderModelResponse> items = llmProviderModelQueryService.listByProviderId(id).stream()
                .map(this::toModelResponse)
                .collect(Collectors.toList());
        return R.ok(items);
    }

    /**
     * 添加单个模型到 Provider。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:model")
    @PostMapping("/addModelByProviderId/{id}")
    public R<LlmProviderModelResponse> addModel(@PathVariable("id") Long id,
                                                 @RequestBody Map<String, Object> body) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        String modelName = (String) body.get("modelName");
        Boolean isDefault = (Boolean) body.getOrDefault("isDefault", false);
        Integer ctxTokens = asNullableInt(body.get("contextWindowTokens"));
        Integer outTokens = asNullableInt(body.get("maxOutputTokens"));
        LlmProviderModel saved = llmProviderModelService.addModel(
                id, p.getProviderCode(), modelName, isDefault, ctxTokens, outTokens);
        return R.ok(toModelResponse(saved));
    }

    /**
     * 批量保存 Provider 的模型配置（多选）。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:model")
    @PutMapping("/saveAllModelsByProviderId/{id}")
    public R<Void> saveAllModels(@PathVariable("id") Long id,
                                  @RequestBody Map<String, Object> body) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        @SuppressWarnings("unchecked")
        List<String> modelNames = (List<String>) body.get("modelNames");
        String defaultModel = (String) body.get("defaultModel");
        Map<String, DiscoveredTokenLimits> tokenLimits = parseTokenLimits(body.get("tokenLimits"));
        llmProviderModelService.saveProviderModels(id, p.getProviderCode(), modelNames, defaultModel, tokenLimits);
        return R.ok();
    }

    /**
     * 删除模型。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:model")
    @DeleteMapping("/deleteModelByProviderIdAndName/{providerId}/{modelName}")
    public R<Void> deleteModel(@PathVariable("providerId") Long id,
                                @PathVariable("modelName") String modelName) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        llmProviderModelService.deleteModel(id, modelName);
        return R.ok();
    }

    /**
     * 启用/禁用模型。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:model")
    @PutMapping("/toggleModelByProviderIdAndName/{providerId}/{modelName}")
    public R<Void> toggleModel(@PathVariable("providerId") Long id,
                                @PathVariable("modelName") String modelName,
                                @RequestBody Map<String, Boolean> body) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        Boolean enabled = body.get("enabled");
        if (enabled == null) {
            return R.fail("enabled 不能为空");
        }
        llmProviderModelService.toggleModel(id, modelName, enabled);
        return R.ok();
    }

    /**
     * 设置默认模型。
     */
    @SaCheckRole(value = {"SUPER_ADMIN", "ADMIN"}, mode = SaMode.OR)
    @SaCheckPermission("llm-provider:model")
    @PutMapping("/setDefaultModelByProviderIdAndName/{providerId}/{modelName}")
    public R<Void> setDefaultModel(@PathVariable("providerId") Long id,
                                    @PathVariable("modelName") String modelName) {
        LlmProvider p = providerService.getById(id);
        if (p == null) {
            return R.fail("Provider 不存在");
        }
        llmProviderModelService.setDefaultModel(id, modelName);
        return R.ok();
    }

    /**
     * 查询指定 modelType 的技能选项。
     *
     * <p>供 Agent 注册/编辑弹窗技能区三段式渲染：{@code capabilitySkills}（模型能力锁定，
     * 不可取消）+ {@code availableOptionalSkills}（可扩展白名单）。modelType 形如
     * {@code deepseek:deepseek-flash}（URL 中冒号需 {@code encodeURIComponent}）；
     * 模型未识别（表中不存在/已删除）时返回降级默认值并标注 {@code degraded=true}，
     * 前端提示「模型未上架，建议使用已上架模型」。</p>
     *
     * <p><b>`M-9`</b>：两列表由能力谓词派生（{@code thinking←reasoning}、{@code web-search←webSearch}；
     * 作业类型技能恒真，见 {@link com.helloai.core.agent.SkillCapabilityRequirements}）；
     * 新增 {@code capabilities}（object；{@code degraded=true} 时为 {@code null}）。
     * 出参字段名与错误码均<b>未变</b>，仅新增 1 个字段。</p>
     */
    @SaCheckPermission("llm-provider:view")
    @GetMapping("/getSkillOptionsByModelType/{modelType}")
    public R<Map<String, Object>> getSkillOptions(@PathVariable("modelType") String modelType) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("modelType", modelType);
        LlmProviderModel capability = llmProviderModelQueryService.findCapabilityByModelType(modelType);
        if (capability == null) {
            // 降级：返回默认可选项，前端提示使用已上架模型（与切换前逐字一致）
            body.put("capabilitySkills", List.of());
            body.put("availableOptionalSkills", List.of("shell", "code-review"));
            body.put("degraded", true);
            body.put("capabilities", null);
            return R.ok(body);
        }
        ModelCapabilities caps = ModelCapabilities.fromRaw(capability.getCapabilities());
        body.put("capabilitySkills", SkillCapabilityRequirements.lockedSkills(caps));
        body.put("availableOptionalSkills", SkillCapabilityRequirements.optionalSkills(caps));
        body.put("degraded", false);
        body.put("capabilities", caps.toRawMap());
        return R.ok(body);
    }

    private LlmProviderModelResponse toModelResponse(LlmProviderModel m) {
        LlmProviderModelResponse r = new LlmProviderModelResponse();
        r.setId(m.getId());
        r.setModelName(m.getModelName());
        r.setIsDefault(m.getIsDefault());
        r.setEnabled(m.getEnabled());
        r.setSortOrder(m.getSortOrder());
        r.setContextWindowTokens(m.getContextWindowTokens());
        r.setMaxOutputTokens(m.getMaxOutputTokens());
        return r;
    }

    /** 整数请求体字段兜底：null / 空串 / 非法 → null（容忍，不因 optional 字段类型漂移 500）。 */
    private static Integer asNullableInt(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解析「发现结果 token 上限」映射（归一 modelName → DiscoveredTokenLimits）；无/非法 → null。 */
    private static Map<String, DiscoveredTokenLimits> parseTokenLimits(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, DiscoveredTokenLimits> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String name = String.valueOf(e.getKey()).trim();
            if (name.isEmpty() || !(e.getValue() instanceof Map<?, ?> lm)) {
                continue;
            }
            Integer ctx = asNullableInt(lm.get("contextWindowTokens"));
            Integer outTok = asNullableInt(lm.get("maxOutputTokens"));
            out.put(name, new DiscoveredTokenLimits(ctx, outTok));
        }
        return out.isEmpty() ? null : out;
    }

    private LlmProviderResponse toResponse(LlmProvider p) {
        LlmProviderResponse r = new LlmProviderResponse();
        r.setId(p.getId());
        r.setProviderCode(p.getProviderCode());
        r.setProviderName(p.getProviderName());
        r.setProtocolType(p.getProtocolType());
        // 当前生效 Base URL / 默认模型：DB > sys_config > yml（PlatformProviderConfigService 已聚合）
        r.setBaseUrl(platformProviderConfigService.getBaseUrl(p.getProviderCode()));
        r.setDefaultModel(platformProviderConfigService.getDefaultModel(p.getProviderCode()));
        r.setEnabled(p.getEnabled());
        r.setBuiltin(p.getBuiltin());
        r.setSortOrder(p.getSortOrder());
        // 接入/计费类型：当前仅支持 API_KEY（按量付费），历史存量在 V175 归一为同一值。
        r.setBillingType("API_KEY");
        r.setExtraConfig(p.getExtraConfig());
        r.setApiKeyConfigured(platformProviderConfigService.isApiKeyConfigured(p.getProviderCode()));
        r.setApiKeyMasked(platformProviderConfigService.maskApiKey(p.getProviderCode()));
        r.setApiKeyFromVault(platformProviderConfigService.isApiKeyFromVault(p.getProviderCode()));
        return r;
    }
}
