package com.helloai.core.planner.clarify;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.policy.RequirementPackage;
import com.helloai.core.planner.search.WebModalCard;
import com.helloai.core.planner.search.WebPageContent;
import com.helloai.core.planner.search.WebSearchOutcome;
import com.helloai.core.planner.search.WebSearchResult;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RoundProcess;
import com.helloai.core.shared.util.LlmJsonSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 澄清对话的 LLM 输出解析与消息协议构造（双模解析 + assistant/user payload 组装）。
 *
 * <p>从 {@link com.helloai.core.planner.service.impl.RequirementClarifyServiceImpl} 拆分
 * （CODE_STYLE §7.8 类规模红线）：主类是意图状态机与 LLM 编排的宿主，本类承载
 * 无状态纯函数族（fence/strip 容错、question/final 双路径归一、structured 校验补缺、
 * 可读正文合成、webSearch 查验键 payload 构造），职责单一且可独立单测。</p>
 *
 * <p>协议类型（{@link RequirementClarifyService.ClarifyReply} 等）为
 * {@link RequirementClarifyService} 接口嵌套类：实现类经成员类型继承可用裸名，
 * 本类非实现类，一律用限定名引用。</p>
 */
@Slf4j
@Component
public class ClarifyReplyParser {

    /** 追问形态（双模协议）：structured 结构化选项式 / freeform 自由文本。
     *  public 供同域协议类（确认卡构造等）跨类引用。 */
    public static final String MODE_STRUCTURED = "structured";
    public static final String MODE_FREEFORM = "freeform";

    /** BizException 附带的 LLM 原始输出摘要截断长度。 */
    private static final int RAW_OUTPUT_SUMMARY_LIMIT = 500;

    /** assistant 消息 payload 的联网搜索查验键（与 mode/progress/questions 同级）。 */
    private static final String PAYLOAD_KEY_WEB_SEARCH = "webSearch";

    /** payload 中「思考 + 检索步骤」的键（RoundProcess 序列化位置）。 */
    private static final String PAYLOAD_KEY_PROCESS = "process";

    /** LLM auto 意图标记的 JSON 键名（CHAT 轮次 LLM 输出末尾隐藏行）。 */
    private static final String INTENT_KEY = "__intent__";

    /** 意图标记值：chat 普通对话 / clarify 需要转入方案澄清。 */
    private static final String INTENT_CHAT = "chat";
    private static final String INTENT_CLARIFY = "clarify";

    /** 意图标记 JSON 行模式：{ "__intent__": "chat|clarify" }（前面无任何字符，末尾无逗号）。 */
    private static final Pattern INTENT_LINE_PATTERN = Pattern.compile(
            "\\{\"__intent__\"\\s*:\\s*\"(chat|clarify)\"\\s*\\}");

    /** 意图标记解析结果（不可变）。 */
    public static class IntentResult {
        private final String intent;
        private final String visibleText;

        public IntentResult(String intent, String visibleText) {
            this.intent = intent;
            this.visibleText = visibleText;
        }

        /** 意图类型：chat 或 clarify。 */
        public String getIntent() { return intent; }
        /** 剥离意图标记后的用户可见文本。 */
        public String getVisibleText() { return visibleText; }
        /** 是否为 clarify 意图。 */
        public boolean isClarify() { return INTENT_CLARIFY.equals(intent); }
    }

    private final ObjectMapper objectMapper;

    /**
     * 显式构造器（绕开 Lombok {@code @RequiredArgsConstructor} 在
     * IDE 增量编译里漏抓新增 final 字段的坑，与主类口径一致）。
     */
    public ClarifyReplyParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 解析 LLM 输出：strip fence 容错 + type/message 必填校验。
     *
     * <p>降级策略（降级是一等公民路径，不是异常）：
     * <ul>
     *   <li>输出完全不是 JSON 且不含 {@code "type"} 字样 → 原文作 freeform 追问落库；</li>
     *   <li>含 {@code "type"} 但解析失败 → 保持抛 BizException 走现有 retry 链路；</li>
     *   <li>structured 追问校验不过（无问题/无选项）→ 降级 freeform。</li>
     * </ul>
     */
    public RequirementClarifyService.ClarifyReply parseReply(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            throw new BizException("澄清 LLM 返回内容为空");
        }
        String cleaned = LlmJsonSanitizer.fixInvalidEscapes(stripToJsonObject(rawOutput));
        RequirementClarifyService.ClarifyReply reply;
        try {
            reply = objectMapper.readValue(cleaned, RequirementClarifyService.ClarifyReply.class);
        } catch (Exception first) {
            // 二级修复：LLM 在 description/message 里裸写英文引号或换行时，
            // 字符串提前结束 ⇒ "was expecting comma to separate Object entries"。这类输出
            // 内容完整，只是不符合 JSON 转义规范，直接抛错等于让用户白等一次完整 LLM 调用。
            // 先试 repairBrokenStrings；仍失败才走原有降级/抛错分支。
            String repaired = LlmJsonSanitizer.repairBrokenStrings(cleaned);
            if (!repaired.equals(cleaned)) {
                try {
                    reply = objectMapper.readValue(repaired, RequirementClarifyService.ClarifyReply.class);
                    log.warn("澄清 LLM 输出 JSON 结构错乱，已通过字符串修复救回: 原始错误={}", first.getMessage());
                } catch (Exception second) {
                    reply = null;
                    log.warn("澄清 LLM 输出 JSON 修复后仍解析失败: first={}, second={}",
                            first.getMessage(), second.getMessage());
                }
            } else {
                reply = null;
            }
            if (reply == null) {
                if (!rawOutput.contains("\"type\"")) {
                    log.warn("澄清 LLM 输出非 JSON，降级为 freeform 追问: {}", summarize(rawOutput));
                    RequirementClarifyService.ClarifyReply fallback = new RequirementClarifyService.ClarifyReply();
                    fallback.setType("question");
                    fallback.setMode(MODE_FREEFORM);
                    fallback.setMessage(rawOutput.trim());
                    return fallback;
                }
                throw new BizException("澄清 LLM 输出 JSON 解析失败: " + first.getMessage()
                        + "; 原始输出摘要: " + summarize(rawOutput));
            }
        }
        if (reply == null || reply.getType() == null) {
            throw new BizException("澄清 LLM 输出缺少 type 字段; 原始输出摘要: " + summarize(rawOutput));
        }
        if ("question".equals(reply.getType())) {
            normalizeQuestionReply(reply, rawOutput);
        } else if ("final".equals(reply.getType())) {
            if (reply.getTitle() == null || reply.getTitle().isBlank()) {
                throw new BizException("澄清 LLM 终稿缺少 title 字段");
            }
            if (reply.getDescription() == null || reply.getDescription().isBlank()) {
                throw new BizException("澄清 LLM 终稿缺少 description 字段");
            }
        } else {
            throw new BizException("澄清 LLM 输出 type 非法: " + reply.getType());
        }
        return reply;
    }

    /**
     * 终稿需求包防御式解析（G-011 S2）：{@code ClarifyReply.packageNode}（JsonNode）→
     * {@code Map<String,Object>} 原样返回。
     *
     * <p>缺失（null）或非 JSON 对象（字符串 / 数组 / 数字）→ null（降级纯文本终稿 =
     * 现状行为，不落库不阻断）；合法对象不二次加工——五字段结构校验与消费统一由
     * {@code RequirementPackageParser} 承担（拆解链读取入口，键空间与 runningSpec 隔离）。</p>
     */
    public Map<String, Object> resolvePackage(RequirementClarifyService.ClarifyReply reply) {
        if (reply == null || reply.getPackageNode() == null || !reply.getPackageNode().isObject()) {
            return null;
        }
        try {
            return objectMapper.convertValue(reply.getPackageNode(),
                    new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            log.warn("澄清终稿 package 转 Map 失败，降级无需求包: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 追问形态归一化：mode 缺省按 freeform；structured 校验不过降级 freeform；
     * structured 合法时补齐缺省 id/value；freeform 形态 message 必填。
     */
    private void normalizeQuestionReply(RequirementClarifyService.ClarifyReply reply, String rawOutput) {
        if (MODE_STRUCTURED.equals(reply.getMode())) {
            if (isStructuredValid(reply)) {
                fillStructuredDefaults(reply);
                return;
            }
            log.warn("澄清 structured 追问校验失败，降级 freeform: {}", summarize(rawOutput));
            reply.setQuestions(null);
        }
        reply.setMode(MODE_FREEFORM);
        if (reply.getMessage() == null || reply.getMessage().isBlank()) {
            throw new BizException("澄清 LLM 追问缺少 message 字段");
        }
    }

    /** structured 追问最低要求：至少一题，每题有文本且至少一个带 label 的选项。 */
    private boolean isStructuredValid(RequirementClarifyService.ClarifyReply reply) {
        if (reply.getQuestions() == null || reply.getQuestions().isEmpty()) {
            return false;
        }
        for (RequirementClarifyService.ClarifyQuestion question : reply.getQuestions()) {
            if (question == null || question.getText() == null || question.getText().isBlank()) {
                return false;
            }
            if (question.getOptions() == null || question.getOptions().isEmpty()) {
                return false;
            }
            for (RequirementClarifyService.ClarifyOption option : question.getOptions()) {
                if (option == null || option.getLabel() == null || option.getLabel().isBlank()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** structured 合法后补齐缺省值：问题 id 缺失用 q{序号}，选项 value 缺失用 label。 */
    private void fillStructuredDefaults(RequirementClarifyService.ClarifyReply reply) {
        int idx = 1;
        for (RequirementClarifyService.ClarifyQuestion question : reply.getQuestions()) {
            if (question.getId() == null || question.getId().isBlank()) {
                question.setId("q" + idx);
            }
            idx++;
            for (RequirementClarifyService.ClarifyOption option : question.getOptions()) {
                if (option.getValue() == null || option.getValue().isBlank()) {
                    option.setValue(option.getLabel());
                }
            }
        }
    }

    /**
     * assistant 消息可读正文：structured 时把引导语 + 问题/选项文本合成进 content，
     * 保证 transcript 历史对 LLM 完整可读（payload 丢失也不影响上下文）。
     */
    public String composeAssistantContent(RequirementClarifyService.ClarifyReply reply) {
        if (!MODE_STRUCTURED.equals(reply.getMode())
                || reply.getQuestions() == null || reply.getQuestions().isEmpty()) {
            return reply.getMessage();
        }
        StringBuilder sb = new StringBuilder();
        if (reply.getMessage() != null && !reply.getMessage().isBlank()) {
            sb.append(reply.getMessage().trim());
        }
        int idx = 1;
        for (RequirementClarifyService.ClarifyQuestion question : reply.getQuestions()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            List<String> labels = new ArrayList<>();
            for (RequirementClarifyService.ClarifyOption option : question.getOptions()) {
                labels.add(option.getLabel());
            }
            sb.append(idx++).append(". ").append(question.getText())
                    .append("（选项：").append(String.join(" / ", labels)).append("）");
        }
        return sb.toString();
    }

    /**
     * assistant 消息 payload：{@code {"mode","progress","questions","webSearch"}}；
     * freeform 且无 progress 且无搜索记录时返回 null（纯文本消息）；序列化失败降级 null 不阻断。
     *
     * @param outcome 本轮联网搜索记录（可为 null）；非空时合并 {@code webSearch} 键，
     *                前端据此渲染折叠查验条
     */
    public String buildQuestionPayload(RequirementClarifyService.ClarifyReply reply, WebSearchOutcome outcome) {
        return buildQuestionPayload(reply, outcome, null);
    }

    /**
     * 结构化/自由追问 payload（含过程数据）。
     *
     * @param process 思考与检索步骤（null/空 ⇒ 不写 {@code process} 键，payload 与旧版逐字一致）
     */
    public String buildQuestionPayload(RequirementClarifyService.ClarifyReply reply, WebSearchOutcome outcome,
                                       RoundProcess process) {
        boolean structured = MODE_STRUCTURED.equals(reply.getMode())
                && reply.getQuestions() != null && !reply.getQuestions().isEmpty();
        boolean hasProcess = process != null && !process.isEmpty();
        if (!structured && reply.getProgress() == null && outcome == null && !hasProcess) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", structured ? MODE_STRUCTURED : MODE_FREEFORM);
        if (reply.getProgress() != null) {
            payload.put("progress", reply.getProgress());
        }
        if (structured) {
            payload.put("questions", reply.getQuestions());
        }
        if (outcome != null) {
            payload.put(PAYLOAD_KEY_WEB_SEARCH, buildWebSearchMap(outcome));
        }
        if (hasProcess) {
            payload.put(PAYLOAD_KEY_PROCESS, buildProcessMap(process));
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("澄清 assistant payload 序列化失败，降级纯文本消息", e);
            return null;
        }
    }

    /** 纯搜索/纯过程查验 payload：{@code {"webSearch":{...},"process":{...}}}；序列化失败降级 null。 */
    public String buildWebSearchOnlyPayload(WebSearchOutcome outcome) {
        return buildWebSearchOnlyPayload(outcome, null);
    }

    /**
     * 纯过程 payload（终稿轮 / 纯文本回复）：webSearch 与 process 均可为 null，
     * 二者都为空时返回 null（不写空 payload）。
     */
    public String buildWebSearchOnlyPayload(WebSearchOutcome outcome, RoundProcess process) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (outcome != null) {
            payload.put(PAYLOAD_KEY_WEB_SEARCH, buildWebSearchMap(outcome));
        }
        if (process != null && !process.isEmpty()) {
            payload.put(PAYLOAD_KEY_PROCESS, buildProcessMap(process));
        }
        if (payload.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("澄清终稿轮 webSearch payload 序列化失败，降级纯文本消息", e);
            return null;
        }
    }

    /**
     * 过程数据 → payload 嵌套 Map：{@code thinking}（思考全文）+ {@code steps}（步骤文本列表）。
     *
     * <p>前端据此在消息上方渲染可折叠的「思考与检索过程」区——done 后与刷新后都能回看，
     * 对齐 DeepSeek 网页版「已深度思考（用时 N 秒）」与 ChatGPT「Thinking」面板。</p>
     */
    private Map<String, Object> buildProcessMap(RoundProcess process) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (process.thinking() != null && !process.thinking().isBlank()) {
            map.put("thinking", process.thinking());
        }
        if (process.steps() != null && !process.steps().isEmpty()) {
            map.put("steps", process.steps());
        }
        return map;
    }

    /**
     * 搜索记录 → payload 嵌套 Map：provider/query/queries/costMs/total/results，
     * 失败时附 failed/reason；queries 为本轮实际尝试过的搜索词（多候选词顺序降级时多条），
     * results 每条含 title/url/snippet/siteName（前端查验条展开用）。
     */
    private Map<String, Object> buildWebSearchMap(WebSearchOutcome outcome) {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("provider", outcome.getProvider());
        trace.put("query", outcome.getQuery());
        if (outcome.getQueries() != null && !outcome.getQueries().isEmpty()) {
            trace.put("queries", outcome.getQueries());
        }
        trace.put("costMs", outcome.getCostMs());
        trace.put("total", outcome.getTotal());
        if (outcome.isFailed()) {
            trace.put("failed", true);
            trace.put("reason", outcome.getReason());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (WebSearchResult r : outcome.getResults()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", r.getTitle());
            item.put("url", r.getUrl());
            item.put("snippet", r.getSnippet());
            item.put("siteName", r.getSiteName());
            items.add(item);
        }
        trace.put("results", items);
        // W-7 模态卡：结构化垂域数据（天气/金价/股票…）随 payload 落库供前端查验。
        // 注意不得遗漏——历史上 outcome.modalCards=2（日志已证）却因本处未序列化而在
        // payload 恒缺失（与 orchestrator 循环短路是串行链路上两个独立漏点）。
        if (outcome.getModalCards() != null && !outcome.getModalCards().isEmpty()) {
            List<Map<String, Object>> cards = new ArrayList<>();
            for (WebModalCard c : outcome.getModalCards()) {
                Map<String, Object> card = new LinkedHashMap<>();
                card.put("type", c.getType());
                card.put("title", c.getTitle());
                card.put("summary", c.getSummary());
                cards.add(card);
            }
            trace.put("modalCards", cards);
        }
        // URL 直取记录（含失败记录可查验）；无 URL 时不落键，前端忽略未知键零兼容成本
        if (outcome.getFetchedPages() != null && !outcome.getFetchedPages().isEmpty()) {
            List<Map<String, Object>> fetched = new ArrayList<>();
            for (WebPageContent p : outcome.getFetchedPages()) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("url", p.getUrl());
                f.put("title", p.getTitle());
                f.put("ok", p.isOk());
                if (p.isMetaOnly()) {
                    f.put("metaOnly", true);
                }
                f.put("textChars", p.getText() == null ? 0 : p.getText().length());
                if (!p.isOk()) {
                    f.put("reason", p.getReason());
                }
                fetched.add(f);
            }
            trace.put("fetched", fetched);
        }
        return trace;
    }

    /** user 消息 payload：{@code {"selections":[...]}}；无选择时返回 null；序列化失败降级 null。 */
    public String buildSelectionPayload(List<RequirementClarifyService.ClarifySelection> selections) {
        if (selections == null || selections.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(Map.of("selections", selections));
        } catch (Exception e) {
            log.warn("澄清选择快照序列化失败，降级纯文本消息", e);
            return null;
        }
    }

    /**
     * 工作台转任务种子消息 payload（`SP-15`）：
     * {@code {"seedSource":"workbench_selected","selectedCount":3,"seedChars":520}}。
     *
     * <p>只作创建时刻审计快照：用户编辑种子正文后 {@code seedChars} 会过期，澄清渲染
     * 按会话当前血缘与正文实时推导，不读本 payload。序列化失败返回 null（降级纯文本消息）。</p>
     */
    public String buildSeedSourcePayload(String seedSource, int selectedCount, int seedChars) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("seedSource", seedSource);
        payload.put("selectedCount", selectedCount);
        payload.put("seedChars", seedChars);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("工作台转任务来源 payload 序列化失败，降级无 payload", e);
            return null;
        }
    }

    /**
     * SP-2 / D10：用终稿需求包里的候选方案合成一张方案卡。
     *
     * <p>选项 {@code value} 直接使用 {@code approach.id}，供用户选择快照做字符串级对账；
     * {@code recommended} 至多一个（沿用终稿里的已选 id，即便来源是推断）。</p>
     */
    public RequirementClarifyService.ClarifyReply buildApproachCard(RequirementPackage pkg) {
        RequirementClarifyService.ClarifyReply card = new RequirementClarifyService.ClarifyReply();
        card.setType("question");
        card.setMode(MODE_STRUCTURED);
        card.setMessage("这个任务存在多个可行方案，需要先确认选哪一种，再出终稿与拆解。");
        RequirementClarifyService.ClarifyQuestion question = new RequirementClarifyService.ClarifyQuestion();
        question.setId("approach");
        question.setText("选哪个方案进入拆解？");
        question.setMultiple(false);
        question.setAllowCustom(true);
        question.setCustomPlaceholder("其他方案请补充说明");
        String selectedId = pkg.selectedApproach() == null ? null : pkg.selectedApproach().id();
        List<RequirementClarifyService.ClarifyOption> options = new ArrayList<>();
        for (RequirementPackage.Approach approach : pkg.approaches()) {
            RequirementClarifyService.ClarifyOption option = new RequirementClarifyService.ClarifyOption();
            option.setValue(approach.id());
            option.setLabel(approachLabel(approach));
            option.setRecommended(selectedId != null && selectedId.equals(approach.id()));
            options.add(option);
        }
        question.setOptions(options);
        card.setQuestions(List.of(question));
        return card;
    }

    /** 方案卡选项文案：id｜名称：做法（取舍：…；…）。 */
    private String approachLabel(RequirementPackage.Approach approach) {
        StringBuilder label = new StringBuilder(approach.id()).append("｜").append(approach.name());
        if (approach.summary() != null && !approach.summary().isBlank()) {
            label.append("：").append(approach.summary());
        }
        if (approach.tradeoffs() != null && !approach.tradeoffs().isEmpty()) {
            label.append("（取舍：").append(String.join("；", approach.tradeoffs())).append("）");
        }
        return label.toString();
    }

    /** 最近一条 user 消息中 {@code questionId=approach} 的选择值；无则空列表。 */
    public List<String> latestApproachSelections(List<RequirementMessage> messages) {
        if (messages == null) {
            return List.of();
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            RequirementMessage message = messages.get(i);
            if (!"user".equals(message.getRole()) || message.getPayload() == null) {
                continue;
            }
            try {
                JsonNode selections = objectMapper.readTree(message.getPayload()).path("selections");
                if (!selections.isArray()) {
                    continue;
                }
                List<String> values = new ArrayList<>();
                for (JsonNode selection : selections) {
                    if (!"approach".equals(selection.path("questionId").asText())) {
                        continue;
                    }
                    for (JsonNode value : selection.path("values")) {
                        if (!value.asText().isBlank()) {
                            values.add(value.asText());
                        }
                    }
                }
                if (!values.isEmpty()) {
                    return values;
                }
            } catch (Exception e) {
                log.debug("方案选择快照解析失败，跳过: err={}", e.getMessage());
            }
        }
        return List.of();
    }

    /** 会话中是否已有方案卡（助手 payload 的 {@code questions[].id=approach}）。 */
    public boolean hasApproachCard(List<RequirementMessage> messages) {
        if (messages == null) {
            return false;
        }
        for (RequirementMessage message : messages) {
            if (!"assistant".equals(message.getRole()) || message.getPayload() == null) {
                continue;
            }
            try {
                JsonNode questions = objectMapper.readTree(message.getPayload()).path("questions");
                if (!questions.isArray()) {
                    continue;
                }
                for (JsonNode question : questions) {
                    if ("approach".equals(question.path("id").asText())) {
                        return true;
                    }
                }
            } catch (Exception e) {
                log.debug("方案卡 payload 解析失败，跳过: err={}", e.getMessage());
            }
        }
        return false;
    }

    /**
     * CHAT 轮结构化追问宽松解析：仅认可 type=question 且 mode=structured 且校验合法；     * 其余（freeform/final/非 JSON/解析失败）一律返回 null → 调用方按纯文本落库。
     * 不抛异常：CHAT 是自由对话，LLM 输出 JSON 仅是引导型增强（需要用户回答时出推荐卡片），
     * 失败降级为普通聊天，与 CLARIFY 的 parseReply 严格路径完全隔离。
     */
    public RequirementClarifyService.ClarifyReply tryParseChatStructured(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return null;
        }
        try {
            String cleaned = LlmJsonSanitizer.fixInvalidEscapes(stripToJsonObject(rawOutput));
            RequirementClarifyService.ClarifyReply reply =
                    objectMapper.readValue(cleaned, RequirementClarifyService.ClarifyReply.class);
            if (!"question".equals(reply.getType()) || !MODE_STRUCTURED.equals(reply.getMode())) {
                return null;
            }
            if (!isStructuredValid(reply)) {
                return null;
            }
            fillStructuredDefaults(reply);
            return reply;
        } catch (Exception e) {
            return null;
        }
    }

    /** 剥离 markdown 代码块围栏，并兜底截取首尾花括号之间的 JSON 对象（照 stripToJsonArray 改花括号版）。 */
    private String stripToJsonObject(String raw) {
        String cleaned = raw.trim();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            if (firstNewline > 0) {
                cleaned = cleaned.substring(firstNewline + 1);
            }
            int fenceEnd = cleaned.lastIndexOf("```");
            if (fenceEnd >= 0) {
                cleaned = cleaned.substring(0, fenceEnd);
            }
            cleaned = cleaned.trim();
        }
        if (!cleaned.startsWith("{")) {
            int start = cleaned.indexOf('{');
            int end = cleaned.lastIndexOf('}');
            if (start >= 0 && end > start) {
                cleaned = cleaned.substring(start, end + 1);
            }
        }
        return cleaned;
    }

    /**
     * 解析 CHAT 轮 LLM 输出末尾的隐藏意图标记（ZLAgent auto 模式）。
     *
     * <p>取最后一行，尝试匹配 {@code {"__intent__": "chat"|"clarify"}} 模式；
     * 匹配成功返回意图类型 + 剥离标记后的可见文本；匹配失败/解析异常默认返回 chat + 原文本。
     * 保守原则：宁可漏判不误判，LLM 偶尔不遵守格式时用户仍可通过 /planner 命令手动触发。</p>
     *
     * @param rawOutput LLM 完整输出（含末尾意图标记）
     * @return 意图解析结果（非 null）
     */
    public IntentResult parseIntent(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return new IntentResult(INTENT_CHAT, rawOutput == null ? "" : rawOutput);
        }
        String trimmed = rawOutput.trim();
        int lastNewline = trimmed.lastIndexOf('\n');
        String lastLine = lastNewline >= 0 ? trimmed.substring(lastNewline + 1).trim() : trimmed;
        // 宽松正则匹配：{"__intent__": "chat"} 或 {"__intent__": "clarify"}
        java.util.regex.Matcher m = INTENT_LINE_PATTERN.matcher(lastLine);
        if (m.matches()) {
            String intent = m.group(1);
            // 剥离最后一行（保留可见文本）
            String visible = lastNewline >= 0 ? trimmed.substring(0, lastNewline).trim() : "";
            if (visible.isEmpty()) {
                // 防御：LLM 只输出了意图标记没有正文，回退原文本
                return new IntentResult(INTENT_CHAT, trimmed);
            }
            // 只接受 chat/clarify，其他值保守视为 chat
            if (INTENT_CHAT.equals(intent) || INTENT_CLARIFY.equals(intent)) {
                return new IntentResult(intent, visible);
            }
            return new IntentResult(INTENT_CHAT, visible);
        }
        // 尝试 JSON 解析（兼容 LLM 可能带尾部空格或逗号的情况）
        try {
            JsonNode node = objectMapper.readTree(lastLine);
            if (node.has(INTENT_KEY)) {
                String intent = node.get(INTENT_KEY).asText();
                String visible = lastNewline >= 0 ? trimmed.substring(0, lastNewline).trim() : "";
                if (visible.isEmpty()) {
                    return new IntentResult(INTENT_CHAT, trimmed);
                }
                if (INTENT_CHAT.equals(intent) || INTENT_CLARIFY.equals(intent)) {
                    return new IntentResult(intent, visible);
                }
                return new IntentResult(INTENT_CHAT, visible);
            }
        } catch (Exception ignored) {
            // JSON 解析失败，默认 chat
        }
        return new IntentResult(INTENT_CHAT, trimmed);
    }

    private String summarize(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() <= RAW_OUTPUT_SUMMARY_LIMIT
                ? trimmed : trimmed.substring(0, RAW_OUTPUT_SUMMARY_LIMIT) + "...";
    }
}
