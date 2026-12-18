package com.helloai.core.system.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
import com.helloai.core.system.dto.DiscoveredTokenLimits;
import com.helloai.core.system.entity.LlmProviderModel;
import com.helloai.core.system.mapper.LlmProviderModelMapper;
import com.helloai.core.system.port.ModelCapabilities;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import com.helloai.core.system.service.LlmProviderModelService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LLM Provider 模型业务服务实现。
 *
 * <p>负责 Provider 模型的 CRUD、默认模型管理、启用/禁用切换。
 * 模型可以随时禁用/删除（含默认模型与最后一个模型），用于处理下线、过期模型；
 * 删除或禁用当前默认模型时，如果仍有其他启用模型，会自动把第一个启用模型设为默认；
 * 没有启用模型时 Provider 暂无可用模型，运行侧按既有“无可用模型”路径处理。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmProviderModelServiceImpl extends ServiceImpl<LlmProviderModelMapper, LlmProviderModel>
        implements LlmProviderModelService {

    private final LlmProviderModelQueryService llmProviderModelQueryService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveProviderModels(Long providerId, String providerCode, List<String> modelNames, String defaultModel) {
        saveProviderModels(providerId, providerCode, modelNames, defaultModel, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveProviderModels(Long providerId, String providerCode, List<String> modelNames, String defaultModel,
                                   Map<String, DiscoveredTokenLimits> tokenLimits) {
        if (providerId == null) {
            throw new BizException("Provider ID 不能为空");
        }
        if (modelNames == null || modelNames.isEmpty()) {
            throw new BizException("请至少选择一个可用模型");
        }
        if (defaultModel == null || defaultModel.isBlank()) {
            throw new BizException("请设置默认模型");
        }
        if (!modelNames.contains(defaultModel)) {
            throw new BizException("默认模型必须在已选模型列表中");
        }

        // 勾选集合 = 本次要启用的模型；既有但未勾选的模型只禁用、不删除（删除走独立接口），
        // 以便下线/过期模型可临时禁用且保留能力谓词与 token 上限。
        // 原实现「先删后插」会连带清掉未勾选模型与既有能力/上限，且无法区分禁用与删除。
        Map<String, LlmProviderModel> existingByName = new LinkedHashMap<>();
        List<LlmProviderModel> existingModels = list(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getDeleted, 0));
        if (existingModels != null) {
            for (LlmProviderModel existing : existingModels) {
                if (existing.getModelName() != null) {
                    existingByName.put(existing.getModelName().trim(), existing);
                }
            }
        }
        Set<String> selectedNames = new LinkedHashSet<>();
        List<String> normalizedNames = new ArrayList<>();
        for (String modelName : modelNames) {
            if (modelName == null || modelName.isBlank()) {
                continue;
            }
            String normalizedName = modelName.trim();
            if (selectedNames.add(normalizedName)) {
                normalizedNames.add(normalizedName);
            }
        }
        String normalizedDefault = defaultModel.trim();
        // 未勾选的既有模型 → 禁用并取消默认（保留行与能力/上限，管理员可重新勾选启用）。
        for (LlmProviderModel existing : existingByName.values()) {
            String name = existing.getModelName().trim();
            if (!selectedNames.contains(name)) {
                existing.setEnabled(0);
                existing.setIsDefault(0);
                updateById(existing);
            }
        }
        int sortOrder = 10;
        for (String normalizedName : normalizedNames) {
            LlmProviderModel existing = existingByName.get(normalizedName);
            if (existing != null) {
                existing.setEnabled(1);
                existing.setIsDefault(normalizedName.equals(normalizedDefault) ? 1 : 0);
                Map<String, Object> caps = existing.getCapabilities();
                if (caps == null || caps.isEmpty()) {
                    // 旧行缺谓词时补保守面，避免后续执行面把未知能力当成可用（fail-closed）。
                    existing.setCapabilities(ModelCapabilities.conservative().toRawMap());
                }
                applyTokenLimits(existing, tokenLimits, normalizedName);
                sortOrder += 10;
                updateById(existing);
                continue;
            }
            LlmProviderModel model = new LlmProviderModel();
            model.setProviderId(providerId);
            model.setProviderCode(providerCode);
            model.setModelName(normalizedName);
            model.setIsDefault(normalizedName.equals(normalizedDefault) ? 1 : 0);
            model.setEnabled(1);
            model.setSortOrder(sortOrder);
            // `V112` 已摘掉 capabilities 列默认值 ⇒ 任何 INSERT 必须显式写保守面（fail-closed）。
            model.setCapabilities(ModelCapabilities.conservative().toRawMap());
            applyTokenLimits(model, tokenLimits, normalizedName);
            sortOrder += 10;
            save(model);
        }

        log.info("Provider 模型配置已保存: providerId={}, providerCode={}, models={}, default={}",
                providerId, providerCode, modelNames, defaultModel);
    }

    private static void applyTokenLimits(LlmProviderModel model,
                                         Map<String, DiscoveredTokenLimits> tokenLimits,
                                         String normalizedName) {
        if (tokenLimits == null) {
            return;
        }
        DiscoveredTokenLimits limits = tokenLimits.get(normalizedName);
        if (limits != null) {
            model.setContextWindowTokens(limits.contextWindowTokens());
            model.setMaxOutputTokens(limits.maxOutputTokens());
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void setDefaultModel(Long providerId, String modelName) {
        if (providerId == null || modelName == null || modelName.isBlank()) {
            throw new BizException("Provider ID 和模型名称不能为空");
        }

        // 校验模型存在且启用
        LlmProviderModel target = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getModelName, modelName.trim())
                .eq(LlmProviderModel::getEnabled, 1)
                .eq(LlmProviderModel::getDeleted, 0));
        if (target == null) {
            throw new BizException("模型不存在或未启用: " + modelName);
        }

        // 清除该 Provider 的所有默认标记
        LlmProviderModel clearDefault = new LlmProviderModel();
        clearDefault.setIsDefault(0);
        update(clearDefault, new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getIsDefault, 1));

        // 设置新的默认模型
        target.setIsDefault(1);
        updateById(target);

        log.info("Provider 默认模型已设置: providerId={}, modelName={}", providerId, modelName);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public LlmProviderModel addModel(Long providerId, String providerCode, String modelName, boolean isDefault) {
        return addModel(providerId, providerCode, modelName, isDefault, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public LlmProviderModel addModel(Long providerId, String providerCode, String modelName, boolean isDefault,
                                     Integer contextWindowTokens, Integer maxOutputTokens) {
        if (providerId == null || modelName == null || modelName.isBlank()) {
            throw new BizException("Provider ID 和模型名称不能为空");
        }

        // 校验模型是否已存在
        long count = count(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getModelName, modelName.trim())
                .eq(LlmProviderModel::getDeleted, 0));
        if (count > 0) {
            throw new BizException("模型已存在: " + modelName);
        }

        // 如果是默认模型，先清除其他默认
        if (isDefault) {
            LlmProviderModel clearDefault = new LlmProviderModel();
            clearDefault.setIsDefault(0);
            update(clearDefault, new LambdaQueryWrapper<LlmProviderModel>()
                    .eq(LlmProviderModel::getProviderId, providerId)
                    .eq(LlmProviderModel::getIsDefault, 1));
        }

        LlmProviderModel model = new LlmProviderModel();
        model.setProviderId(providerId);
        model.setProviderCode(providerCode);
        model.setModelName(modelName.trim());
        model.setIsDefault(isDefault ? 1 : 0);
        model.setEnabled(1);
        // 排序放到最后
        long maxSort = llmProviderModelQueryService.countByProviderId(providerId);
        model.setSortOrder((int) (maxSort * 10 + 100));
        // `M-9`：`V112` 摘掉 capabilities 列默认值后，新增模型必须显式写谓词（否则 NOT NULL 违约 →
        // 「添加模型」500）。新行能力未知 ⇒ 保守面（text-only、无 reasoning/工具/联网，fail-closed）。
        model.setCapabilities(ModelCapabilities.conservative().toRawMap());
        // `LP-3`：token 上限随「发现模型」归一结果透传落库（未知为 null，不兜错）。
        model.setContextWindowTokens(contextWindowTokens);
        model.setMaxOutputTokens(maxOutputTokens);
        save(model);

        log.info("Provider 模型已添加: providerId={}, modelName={}, isDefault={}, ctxTokens={}, outTokens={}",
                providerId, modelName, isDefault, contextWindowTokens, maxOutputTokens);
        return model;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteModel(Long providerId, String modelName) {
        if (providerId == null || modelName == null || modelName.isBlank()) {
            throw new BizException("Provider ID 和模型名称不能为空");
        }

        LlmProviderModel model = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getModelName, modelName.trim())
                .eq(LlmProviderModel::getDeleted, 0));
        if (model == null) {
            throw new BizException("模型不存在: " + modelName);
        }

        boolean wasDefault = Integer.valueOf(1).equals(model.getIsDefault());
        removeById(model.getId());
        if (wasDefault) {
            promoteFirstEnabledIfNeeded(providerId);
        }
        log.info("Provider 模型已删除: providerId={}, modelName={}", providerId, modelName);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void toggleModel(Long providerId, String modelName, boolean enabled) {
        if (providerId == null || modelName == null || modelName.isBlank()) {
            throw new BizException("Provider ID 和模型名称不能为空");
        }

        LlmProviderModel model = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getModelName, modelName.trim())
                .eq(LlmProviderModel::getDeleted, 0));
        if (model == null) {
            throw new BizException("模型不存在: " + modelName);
        }

        boolean wasDefault = Integer.valueOf(1).equals(model.getIsDefault());
        if (!enabled && wasDefault) {
            // 默认模型被禁用时取消其默认标记，避免管理侧把已禁用模型显示为“可用默认”。
            model.setIsDefault(0);
        }
        model.setEnabled(enabled ? 1 : 0);
        updateById(model);
        if (!enabled) {
            if (wasDefault) {
                promoteFirstEnabledIfNeeded(providerId);
            }
        } else {
            // 重新启用模型且 Provider 当前无启用默认模型时，让该模型成为默认候选。
            LlmProviderModel defaultModel = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                    .eq(LlmProviderModel::getProviderId, providerId)
                    .eq(LlmProviderModel::getIsDefault, 1)
                    .eq(LlmProviderModel::getEnabled, 1)
                    .eq(LlmProviderModel::getDeleted, 0)
                    .last("LIMIT 1"));
            if (defaultModel == null) {
                model.setIsDefault(1);
                updateById(model);
            }
        }
        log.info("Provider 模型已{}: providerId={}, modelName={}", enabled ? "启用" : "禁用", providerId, modelName);
    }

    /**
     * 当前默认模型失效（被禁用/删除）后，把第一个仍启用的模型提升为默认；
     * 没有启用模型时不强行设置默认，允许管理员继续清理已下线模型。
     */
    private void promoteFirstEnabledIfNeeded(Long providerId) {
        LlmProviderModel defaultModel = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getIsDefault, 1)
                .eq(LlmProviderModel::getEnabled, 1)
                .eq(LlmProviderModel::getDeleted, 0)
                .last("LIMIT 1"));
        if (defaultModel != null) {
            return;
        }
        LlmProviderModel candidate = getOne(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getEnabled, 1)
                .eq(LlmProviderModel::getDeleted, 0)
                .orderByAsc(LlmProviderModel::getSortOrder)
                .orderByAsc(LlmProviderModel::getModelName)
                .last("LIMIT 1"));
        if (candidate == null) {
            return;
        }
        candidate.setIsDefault(1);
        updateById(candidate);
        log.info("Provider 默认模型已自动切换: providerId={}, modelName={}", providerId, candidate.getModelName());
    }

    @Override
    public void validateProviderHasEnabledModels(Long providerId) {
        if (providerId == null) {
            throw new BizException("Provider ID 不能为空");
        }
        long enabledCount = count(new LambdaQueryWrapper<LlmProviderModel>()
                .eq(LlmProviderModel::getProviderId, providerId)
                .eq(LlmProviderModel::getEnabled, 1)
                .eq(LlmProviderModel::getDeleted, 0));
        if (enabledCount == 0) {
            throw new BizException("Provider 必须至少有一个启用模型");
        }
    }

    @Override
    public void deleteAllPhysicalByProviderId(Long providerId) {
        if (providerId == null) {
            return;
        }
        baseMapper.deletePhysicalByProviderId(providerId);
    }
}
