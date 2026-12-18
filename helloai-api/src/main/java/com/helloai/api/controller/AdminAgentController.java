package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.helloai.api.dto.PageResult;
import com.helloai.api.dto.admin.AgentCreateRequest;
import com.helloai.api.dto.admin.AgentUpdateRequest;
import com.helloai.api.dto.admin.SleepBatchRequest;
import com.helloai.api.dto.agent.*;
import com.helloai.api.support.AgentBaseUrlResolver;
import com.helloai.api.support.AdminAgentDetailEnrichmentAssembler;
import com.helloai.common.base.BizException;
import com.helloai.common.base.R;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentOnlineStatus;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.core.system.crypto.CredentialFingerprint;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.service.LlmProviderCatalogService;
import com.helloai.core.agent.entity.ActivityLog;
import com.helloai.core.agent.entity.RewardLog;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.system.crypto.AgentApiKeyCipher;
import com.helloai.core.system.service.PromptTemplateService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 管理端 Agent 控制器。
 * 提供 Agent 分页列表（含 workload enrichment）、详情、CRUD、状态切换、
 * 重置 API Key、级联删除、积分明细、活动日志等管理功能。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/agents")
@RequiredArgsConstructor
public class AdminAgentController {

    private final AgentService agentService;
    private final PromptTemplateService promptTemplateService;
    private final LlmProviderCatalogService llmProviderCatalogService;
    private final AgentBaseUrlResolver agentBaseUrlResolver;
    private final AgentApiKeyCipher agentApiKeyCipher;
    private final AdminAgentDetailEnrichmentAssembler detailEnrichmentAssembler;

    // ══════════════════════════════════════════════════════════════
    //  LLM Provider 目录（手动注册平台内 LLM Agent 用）
    // ══════════════════════════════════════════════════════════════

    /**
     * 枚举已配置的 LLM Provider 及其可用性（不含 api-key 明文）。
     * 前端注册 API_KEY_LLM Agent 时按 available=true 过滤下拉选项。
     */
    @GetMapping("/listLlmProviders")
    public R<List<LlmProviderCatalogService.ProviderCatalogItem>> listLlmProviders() {
        return R.ok(llmProviderCatalogService.listProviders());
    }

    // ══════════════════════════════════════════════════════════════
    //  列表（分页 + 筛选 + enrichment）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/list")
    public R<PageResult<AgentListItemVO>> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(value = "role", required = false) String role,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sortBy", defaultValue = "createdAt") String sortBy,
            @RequestParam(value = "sortOrder", defaultValue = "desc") String sortOrder) {

        AgentRole roleFilter = (role != null && !role.isBlank())
                ? AgentRole.valueOf(role.toUpperCase()) : null;
        AgentStatus statusFilter = (status != null && !status.isBlank())
                ? AgentStatus.valueOf(status.toUpperCase()) : null;

        Page<Agent> result = agentService.listAgentsPaged(
                page, pageSize, roleFilter, statusFilter, keyword, sortBy, sortOrder);

        return R.ok(PageResult.of(result, a -> {
            AgentListItemVO vo = new AgentListItemVO();
            vo.setId(a.getId());
            vo.setName(a.getName());
            vo.setRole(a.getRole());
            vo.setAccessType(a.getAccessType());
            // modelType 供编辑弹窗技能区按模型能力渲染
            vo.setModelType(a.getModelType());
            vo.setApiKeyFingerprint(fingerprintOf(a));
            vo.setDescription(a.getRemark());
            vo.setStatus(a.getStatus());
            vo.setOnlineStatus(a.getOnlineStatus());
            vo.setTotalScore(a.getScore());
            // 能力声明列表（任务 required_skills 匹配用，前端编辑弹窗回显）
            vo.setSkills(a.getSkills());

            // enrichment
            Map<String, Integer> wl = agentService.workloadStats(a.getId());
            vo.setAssignedCount(wl.getOrDefault("assignedCount", 0));
            vo.setInProgressCount(wl.getOrDefault("inProgressCount", 0));
            vo.setDoneCount(wl.getOrDefault("doneCount", 0));
            vo.setBlockedCount(wl.getOrDefault("blockedCount", 0));
            vo.setReviewCount(wl.getOrDefault("reviewCount", 0));
            vo.setRank(agentService.scoreRank(a.getId()));
            vo.setCreatedAt(a.getCreateTime());
            // enrichment 字段映射：last_seen_time/last_active_time → lastRequestAt/lastActivityAt
            vo.setLastRequestAt(a.getLastSeenTime());
            vo.setLastActivityAt(a.getLastActiveTime());

            return vo;
        }));
    }

    // ══════════════════════════════════════════════════════════════
    //  详情（enrichment）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/getById/{id}")
    public R<AgentDetailVO> getById(@PathVariable("id") Long id) {
        Agent agent = agentService.getAgentDetail(id);
        if (agent == null) return R.fail("Agent 不存在");

        AgentDetailVO vo = new AgentDetailVO();
        vo.setId(agent.getId());
        vo.setName(agent.getName());
        vo.setRole(agent.getRole());
        vo.setAccessType(agent.getAccessType());
        vo.setDescription(agent.getRemark());
        vo.setStatus(agent.getStatus());
        vo.setTotalScore(agent.getScore());
        vo.setApiKeyFingerprint(fingerprintOf(agent));
        vo.setModelType(agent.getModelType());
        // 详情回显能力声明列表（编辑弹窗整体替换用）
        vo.setSkills(agent.getSkills());

        Map<String, Integer> wl = agentService.workloadStats(id);
        vo.setAssignedCount(wl.getOrDefault("assignedCount", 0));
        vo.setInProgressCount(wl.getOrDefault("inProgressCount", 0));
        vo.setDoneCount(wl.getOrDefault("doneCount", 0));
        vo.setBlockedCount(wl.getOrDefault("blockedCount", 0));
        vo.setReviewCount(wl.getOrDefault("reviewCount", 0));
        vo.setRank(agentService.scoreRank(id));
        vo.setCreatedAt(agent.getCreateTime());
        // enrichment 字段映射：last_seen_time/last_active_time → lastRequestAt/lastActivityAt
        vo.setLastRequestAt(agent.getLastSeenTime());
        vo.setLastActivityAt(agent.getLastActiveTime());

        // 统计奖励/惩罚次数
        vo.setTotalAgents((int) agentService.countAll());
        vo.setTotalRewardRecords((int) agentService.getScoreLogs(id, 1, 1).getTotal());
        vo.setRewardCount((int) agentService.getScoreLogs(id, 1, 99999)
                .getRecords().stream().filter(r -> r.getDelta() > 0).count());
        vo.setPenaltyCount((int) agentService.getScoreLogs(id, 1, 99999)
                .getRecords().stream().filter(r -> r.getDelta() < 0).count());

        // 只读展示补充：在线态、Team 归属、能力/标签、失败与额度、质量画像、最近执行。
        // 全部复用既有服务的数据口径；不改变基础字段与调度语义。
        detailEnrichmentAssembler.enrich(agent, vo);

        return R.ok(vo);
    }

    /**
     * 读接口只返回不可逆 Key 指纹（取认证点查哈希前 24 位，避免为展示解密凭据）。
     */
    private static String fingerprintOf(Agent agent) {
        String hash = agent.getApiKeyHash();
        if (hash != null && hash.length() >= com.helloai.core.system.crypto.CredentialFingerprint.HEX_LENGTH) {
            return hash.substring(0, com.helloai.core.system.crypto.CredentialFingerprint.HEX_LENGTH)
                    .toLowerCase(java.util.Locale.ROOT);
        }
        return null;
    }

    // ══════════════════════════════════════════════════════════════
    //  创建
    // ══════════════════════════════════════════════════════════════

    @SaCheckPermission("agent:add")
    @PostMapping
    public R<AgentRegistrationResponse> create(@RequestBody AgentCreateRequest req) {
        AgentRole role = AgentRole.valueOf(req.getRole().toUpperCase());
        // `G-040`：接入类型由前端显式选、也可留空由服务端推导（有 modelType ⇒ API_KEY_LLM）。
        // 不能不过问就让 `register` 填 CLI_CLIENT —— 那会建出「CLI 客户端 + 平台托管模型」
        // 的非法组合，Agent 建得出来但永远跑不起来。
        AgentAccessType accessType = null;
        if (req.getAccessType() != null && !req.getAccessType().isBlank()) {
            try {
                accessType = AgentAccessType.valueOf(req.getAccessType().trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new BizException(400, "未知接入类型: " + req.getAccessType()
                        + "，可选值 CLI_CLIENT / API_KEY_LLM");
            }
        }
        Agent agent = agentService.registerWithExtras(req.getName(), role, req.getRemark(),
                accessType, req.getModelType(), req.getModelConfig(), req.getSkills());

        AgentRegistrationResponse response = new AgentRegistrationResponse();
        response.setId(agent.getId());
        response.setName(agent.getName());
        response.setRole(agent.getRole().name());
        response.setApiKey(agentApiKeyCipher.decrypt(agent.getApiKey()));
        return R.ok(response);
    }

    // ══════════════════════════════════════════════════════════════
    //  更新
    // ══════════════════════════════════════════════════════════════

    @SaCheckPermission("agent:edit")
    @PutMapping("/updateById/{id}")
    public R<Void> update(@PathVariable("id") Long id, @RequestBody AgentUpdateRequest req) {
        log.info("更新 Agent 请求: id={}, body={}", id, req);
        AgentAccessType accessType = null;
        if (req.getAccessType() != null && !req.getAccessType().isBlank()) {
            try {
                accessType = AgentAccessType.valueOf(req.getAccessType().trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new BizException("不支持的接入类型: " + req.getAccessType());
            }
        }
        boolean updated = agentService.updateAgentDetail(id, req.getName(), req.getModelType(),
                req.getModelConfig(), req.getRemark(), req.getSkills(), accessType);
        if (!updated) return R.fail("Agent 不存在");
        return R.ok();
    }

    // ══════════════════════════════════════════════════════════════
    //  状态
    // ══════════════════════════════════════════════════════════════

    @SaCheckPermission("agent:edit")
    @PostMapping("/updateStatusById/{id}")
    public R<Void> updateStatus(@PathVariable("id") Long id, @RequestBody Map<String, String> body) {
        AgentStatus status = AgentStatus.valueOf(body.get("status").toUpperCase());
        agentService.updateStatus(id, status);
        return R.ok();
    }

    // ══════════════════════════════════════════════════════════════
    //  SLEEPING 状态管理
    //  - sleep/wake 只切 online_status，不动 AgentStatus（管理态/计算态分离）
    //  - 系统不自动 SLEEPING（HeartbeatService + AgentHealthCheckTask + AgentMapper 已防护）
    // ══════════════════════════════════════════════════════════════

    /**
     * 管理员手动暂停 Agent。
     * <p>设 online_status=SLEEPING，不动 AgentStatus/oldline_reason/offline_time。
     * <br>仅 X-Admin-Token 鉴权的管理员可调用（AuthInterceptor 已拦截）。
     */
    @SaCheckPermission("agent:edit")
    @PostMapping("/sleepById/{id}")
    public R<Map<String, Object>> sleep(@PathVariable("id") Long id,
                                         @RequestBody(required = false) Map<String, String> body,
                                         HttpServletRequest request) {
        String operator = operatorOf(request);
        String reason = body == null ? null : body.get("reason");
        Agent agent = agentService.sleepAgent(id, operator, reason);
        return R.ok(toSleepWakeVO(agent, "sleep"));
    }

    /**
     * 管理员手动恢复 Agent。
     * <p>设 online_status=OFFLINE（不强行 ONLINE，让系统心跳自然计算 IDLE/ONLINE）。
     * <br>仅 X-Admin-Token 鉴权的管理员可调用。
     */
    @SaCheckPermission("agent:edit")
    @PostMapping("/wakeById/{id}")
    public R<Map<String, Object>> wake(@PathVariable("id") Long id,
                                        @RequestBody(required = false) Map<String, String> body,
                                        HttpServletRequest request) {
        String operator = operatorOf(request);
        String reason = body == null ? null : body.get("reason");
        Agent agent = agentService.wakeAgent(id, operator, reason);
        return R.ok(toSleepWakeVO(agent, "wake"));
    }

    /**
     * 批量暂停 Agent。
     *
     * <p>支持部分成功/失败：返回结构见 {@code AgentService.sleepAgentBatch}。
     * <br>仅 X-Admin-Token 鉴权的管理员可调用。
     */
    @SaCheckPermission("agent:edit")
    @PostMapping("/sleepBatch")
    public R<Map<String, Object>> sleepBatch(@RequestBody SleepBatchRequest req,
                                              HttpServletRequest request) {
        if (req == null || req.getAgentIds() == null || req.getAgentIds().isEmpty()) {
            return R.fail("agentIds 不能为空");
        }
        String operator = operatorOf(request);
        Map<String, Object> result = agentService.sleepAgentBatch(
                req.getAgentIds(), operator, req.getReason());
        return R.ok(result);
    }

    /**
     * 查询 SLEEPING 状态的 Agent 列表。
     *
     * @param role 可选；为空时返回所有角色的 SLEEPING Agent
     * <br>仅 X-Admin-Token 鉴权的管理员可调用。
     */
    @GetMapping("/listSleeping")
    public R<List<SleepingAgentVO>> sleeping(
            @RequestParam(value = "role", required = false) String role) {
        AgentRole roleFilter = (role != null && !role.isBlank())
                ? AgentRole.valueOf(role.toUpperCase()) : null;
        List<Agent> agents = agentService.findSleepingByRole(roleFilter);
        List<SleepingAgentVO> vos = new ArrayList<>(agents.size());
        for (Agent a : agents) {
            SleepingAgentVO vo = new SleepingAgentVO();
            vo.setId(a.getId());
            vo.setName(a.getName());
            vo.setRole(a.getRole());
            vo.setOnlineStatus(a.getOnlineStatus());
            vo.setUpdateBy(a.getUpdateBy());
            vo.setUpdateTime(a.getUpdateTime());
            vos.add(vo);
        }
        log.debug("查询 SLEEPING Agent: role={}, count={}", roleFilter, vos.size());
        return R.ok(vos);
    }

    /**
     * 从 request 属性中取操作人（AuthInterceptor 注入的 _authName），
     * 未拿到时回退 "admin"（与 Service 层的默认一致）。
     */
    private String operatorOf(HttpServletRequest request) {
        Object name = request.getAttribute("_authName");
        return name != null ? String.valueOf(name) : "admin";
    }

    /**
     * sleep/wake 响应 VO：返回 agent 关键状态变更信息。
     */
    private Map<String, Object> toSleepWakeVO(Agent agent, String action) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("agentId", agent.getId());
        vo.put("agentName", agent.getName());
        vo.put("action", action);
        vo.put("onlineStatus", agent.getOnlineStatus());
        vo.put("updateBy", agent.getUpdateBy());
        vo.put("updateTime", agent.getUpdateTime());
        return vo;
    }

    // ══════════════════════════════════════════════════════════════
    //  重置 Key
    // ══════════════════════════════════════════════════════════════

    /**
     * 重置 Agent 的对外 API Key，一次性回显明文并附指纹（`M-6`）。
     */
    @SaCheckPermission("agent:key")
    @PostMapping("/resetKeyById/{id}")
    public R<ApiKeyResponse> resetKey(@PathVariable("id") Long id) {
        String newKey = agentService.resetApiKey(id);
        ApiKeyResponse response = new ApiKeyResponse();
        response.setApiKey(newKey);
        response.setFingerprint(CredentialFingerprint.of(newKey));
        return R.ok(response);
    }

    // ══════════════════════════════════════════════════════════════
    //  接入内容生成（管理员视角一键生成 Agent onboarding 文本）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/getOnboardingContentByAgentId/{id}")
    @SaCheckPermission("agent:key")
    public R<AgentOnboardingResponse> getOnboardingContent(@PathVariable("id") Long id,
                                                        HttpServletRequest request) {
        Agent agent = agentService.getById(id);
        if (agent == null) {
            return R.fail("Agent 不存在");
        }
        // 接入内容面向外部 AI Agent（CLI 接入）；内部 LLM Agent 平台密钥自动绑定，无此流程
        if (agent.getAccessType() == AgentAccessType.API_KEY_LLM) {
            return R.fail("内部 LLM Agent 无需接入内容（平台密钥已自动绑定）");
        }

        // 1. 解析 baseUrl（外网地址统一解析：sys_config > yml > 请求推导 > localhost 兜底）
        String baseUrl = agentBaseUrlResolver.resolve(request);

        // 2. 获取纯 SKILL 内容（变量已替换）；api_key 存库为密文，渲染前解密为明文
        String plainApiKey = agentApiKeyCipher.decrypt(agent.getApiKey());
        String skillContent = promptTemplateService.getSkillForAgent(
                agent.getRole().name(), plainApiKey, baseUrl, agent.getName(), agent.getId());

        // 3. 拼装完整接入内容
        String content = promptTemplateService.buildOnboardingContent(
                agent.getRole().name(), plainApiKey, baseUrl, agent.getName(), agent.getId());

        // 4. 组装响应
        AgentOnboardingResponse resp = new AgentOnboardingResponse();
        resp.setAgentId(agent.getId());
        resp.setAgentName(agent.getName());
        resp.setRole(agent.getRole().name());
        resp.setApiKey(plainApiKey);
        resp.setBaseUrl(baseUrl);
        resp.setTitle("复制到 外部GUI 的接入内容");
        resp.setContent(content);
        resp.setSkillContent(skillContent);

        return R.ok(resp);
    }

    /**
     * 下载技能包 ZIP（整体交付）：SKILL.md（占位符已渲染）+ scripts/ 全量脚本 + config.example.json（baseUrl 预填）。
     * zip 内顶层目录为 <role>-skill/，整体解压/复制到 IDE 的 skills 目录即可使用；
     * 只下载单个 SKILL.md 会导致 scripts/ 脚本缺失（找不到 clock.ps1 / config.json），故走整体打包。
     */
    @GetMapping("/getMySkillZipByAgentId/{id}")
    @SaCheckPermission("agent:key")
    public void getSkillZip(@PathVariable("id") Long id,
                            HttpServletRequest request,
                            HttpServletResponse response) throws IOException {
        Agent agent = agentService.getById(id);
        if (agent == null) {
            throw new BizException("Agent 不存在");
        }
        // 与 onboarding 同规则：内部 LLM Agent 平台密钥自动绑定，无接入内容流程
        if (agent.getAccessType() == AgentAccessType.API_KEY_LLM) {
            throw new BizException("内部 LLM Agent 无需接入内容（平台密钥已自动绑定）");
        }

        // 1. 解析 baseUrl（外网地址统一解析：sys_config > yml > 请求推导 > localhost 兜底）
        String baseUrl = agentBaseUrlResolver.resolve(request);

        // 2. 构建技能包（SKILL.md 渲染 + scripts/ 全量脚本）；api_key 存库为密文，渲染前解密为明文
        String plainApiKey = agentApiKeyCipher.decrypt(agent.getApiKey());
        byte[] zip = promptTemplateService.buildSkillPackageZip(
                agent.getRole().name(), plainApiKey, baseUrl, agent.getName(), agent.getId());

        // 3. zip 流响应（role 为 ASCII 标识，用 ASCII filename 避免编码问题）
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition",
                "attachment; filename=\"hello_ai_" + agent.getRole().name().toLowerCase() + "-skill.zip\"");
        response.getOutputStream().write(zip);
    }

    // ══════════════════════════════════════════════════════════════
    //  关联数据统计（删除前风险提示）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/listRelatedCountsByAgentId/{id}")
    public R<AgentRelatedCounts> listRelatedCounts(@PathVariable("id") Long id) {
        Map<String, Object> counts = agentService.getRelatedCounts(id);
        AgentRelatedCounts vo = new AgentRelatedCounts();
        vo.setAgentId((Long) counts.get("agentId"));
        vo.setAgentName((String) counts.get("agentName"));
        vo.setSubTaskCount((Integer) counts.get("subTaskCount"));
        vo.setReviewCount((Integer) counts.get("reviewCount"));
        vo.setRewardCount((Integer) counts.get("rewardCount"));
        vo.setActivityCount((Integer) counts.get("activityCount"));
        return R.ok(vo);
    }

    // ══════════════════════════════════════════════════════════════
    //  级联删除
    // ══════════════════════════════════════════════════════════════

    @SaCheckPermission("agent:delete")
    @DeleteMapping("/deleteById/{id}")
    public R<AgentDeleteResult> delete(@PathVariable("id") Long id,
                                        @RequestBody Map<String, String> body) {
        String confirmName = body.get("confirmName");
        if (confirmName == null || confirmName.isBlank()) {
            return R.fail("请输入 Agent 名称以确认删除");
        }
        Map<String, Object> result = agentService.deleteAgentCascade(id, confirmName);
        AgentDeleteResult vo = new AgentDeleteResult();
        vo.setAgentName((String) result.get("agentName"));
        vo.setSubTaskCount((Integer) result.get("subTaskCount"));
        vo.setReviewCount((Integer) result.get("reviewCount"));
        vo.setRewardCount((Integer) result.get("rewardCount"));
        vo.setActivityCount((Integer) result.get("activityCount"));
        return R.ok(vo);
    }

    // ══════════════════════════════════════════════════════════════
    //  积分明细（分页）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/listScoreLogsByAgentId/{id}")
    public R<PageResult<ScoreLogItem>> listScoreLogs(
            @PathVariable("id") Long id,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
        Page<RewardLog> result = agentService.getScoreLogs(id, page, pageSize);
        return R.ok(PageResult.of(result, r -> {
            ScoreLogItem item = new ScoreLogItem();
            item.setId(r.getId());
            item.setAgentId(r.getAgentId());
            item.setSubTaskId(r.getSubTaskId());
            item.setReason(r.getReason());
            item.setDelta(r.getDelta());
            item.setBalance(r.getBalance());
            item.setCreateTime(r.getCreateTime());
            return item;
        }));
    }

    // ══════════════════════════════════════════════════════════════
    //  活动日志（分页）
    // ══════════════════════════════════════════════════════════════

    @GetMapping("/listActivityLogsByAgentId/{id}")
    public R<PageResult<ActivityLogItem>> listActivityLogs(
            @PathVariable("id") Long id,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(value = "action", required = false) String action) {
        Page<ActivityLog> result = agentService.getActivityLogs(id, page, pageSize, action);
        return R.ok(PageResult.of(result, r -> {
            ActivityLogItem item = new ActivityLogItem();
            item.setId(r.getId());
            item.setAgentId(r.getAgentId());
            item.setSubTaskId(r.getSubTaskId());
            item.setAction(r.getAction());
            item.setSummary(r.getAction());
            item.setLevel(r.getLevel());
            item.setCreateTime(r.getCreateTime());
            return item;
        }));
    }
}
