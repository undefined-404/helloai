package com.helloai.core.planner.intent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.config.GitChangeIntentProperties;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 仓库修改意图分析（`G-059`）：判断选中对话是否要**修改 git 仓库代码**。
 *
 * <p><b>定位</b>：只做提示 / 预填 / 澄清，<b>不直接产生可派发的 git 任务</b>——
 * 确定性入口是 `/git-change`（见 design §4）。低于阈值 / 多仓库 / 无地址一律降级
 * `AMBIGUOUS`，由 UI 追问；LLM 失败同样降级，绝不抛异常阻断转任务。</p>
 *
 * <p><b>通道</b>：与澄清主回复同源——{@link PlatformAgentExecutionService#executeSync}
 * + 平台内 PLANNER Agent（`deepseek-flash` 档），不另引第二个 Key。</p>
 */
@Slf4j
@Component
public class GitIntentAssessor {

    /** 场景标识（日志可观测 / 测试 stub 精确匹配）。 */
    public static final String SCENE = "git_intent_assess";

    public static final String INTENT_MODIFY_REPO = "MODIFY_REPO";
    public static final String INTENT_ANALYZE_REPO = "ANALYZE_REPO";
    public static final String INTENT_NO_REPO = "NO_REPO";
    public static final String INTENT_AMBIGUOUS = "AMBIGUOUS";

    private static final String PROMPT_TEMPLATE_PATH = "prompts/git-intent-assess.md";

    /** 单条消息注入上限（字符）；超长截断并标注，避免整段堆积把 prompt 撑爆。 */
    private static final int MESSAGE_CHAR_LIMIT = 2000;

    /** 全部消息注入上限（字符）。 */
    private static final int TRANSCRIPT_CHAR_LIMIT = 20000;

    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[^\\s\"'<>)\\]]+", Pattern.CASE_INSENSITIVE);

    private final PlatformAgentExecutionService platformAgentExecutionService;
    private final PlannerAgentPicker plannerAgentPicker;
    private final RequirementMessageService messageService;
    private final RequirementConversationService conversationService;
    private final GitChangeIntentProperties properties;
    private final ObjectMapper objectMapper;

    public GitIntentAssessor(PlatformAgentExecutionService platformAgentExecutionService,
                             PlannerAgentPicker plannerAgentPicker,
                             RequirementMessageService messageService,
                             RequirementConversationService conversationService,
                             GitChangeIntentProperties properties,
                             ObjectMapper objectMapper) {
        this.platformAgentExecutionService = platformAgentExecutionService;
        this.plannerAgentPicker = plannerAgentPicker;
        this.messageService = messageService;
        this.conversationService = conversationService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 分析选中消息的意图。
     *
     * @param conversationId     会话 id（用于取消息并校验归属）
     * @param selectedMessageIds 勾选的消息；{@code null} = 全选（兼容旧前端）
     * @return 永不抛异常的结论；失败降级 {@link #INTENT_AMBIGUOUS}
     */
    public Assessment assess(Long conversationId, List<Long> selectedMessageIds) {
        try {
            List<RequirementMessage> messages = selectMessages(conversationId, selectedMessageIds);
            if (messages.isEmpty()) {
                return Assessment.ambiguous("没有可分析的会话消息", false);
            }
            String transcript = buildTranscript(messages);
            String prompt = renderPrompt(transcript, extractUrls(transcript));
            AgentProfileSnapshot planner = plannerAgentPicker.pick(null);
            if (planner == null) {
                return Assessment.ambiguous("无可用 PLANNER，无法分析意图", true);
            }
            AgentTask agentTask = AgentTask.builder()
                    .systemPrompt("")
                    .userPrompt(prompt)
                    .context(Map.of("scene", SCENE, "conversationId", conversationId))
                    .requiredCapabilities(Map.of())
                    .build();
            AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
            if (result == null || !result.isSuccess() || result.getOutput() == null) {
                log.warn("仓库意图分析 LLM 失败，降级 AMBIGUOUS: conversationId={}, err={}",
                        conversationId, result == null ? "null" : result.getErrorMessage());
                return Assessment.ambiguous("意图分析调用失败，请手动选择", true);
            }
            return parseAssessed(result.getOutput());
        } catch (Exception e) {
            log.warn("仓库意图分析异常，降级 AMBIGUOUS: conversationId={}, err={}",
                    conversationId, e.toString());
            return Assessment.ambiguous("意图分析异常，请手动选择", true);
        }
    }

    private List<RequirementMessage> selectMessages(Long conversationId, List<Long> selectedIds) {
        Long sourceConversationId = conversationId;
        List<Long> effectiveSelected = selectedIds;
        if (effectiveSelected == null) {
            // G-059：由工作台转出的需求会话，真正的内容在**父助理会话**里；
            // 未显式传选择时按会话上记录的勾选集合（forkedMessageIds）回溯。
            RequirementConversation conversation = conversationService.getById(conversationId);
            if (conversation != null && conversation.getParentConversationId() != null
                    && conversation.getForkedMessageIds() != null
                    && !conversation.getForkedMessageIds().isEmpty()) {
                sourceConversationId = conversation.getParentConversationId();
                List<Long> ids = new ArrayList<>();
                for (Object raw : (List<?>) conversation.getForkedMessageIds()) {
                    if (raw != null) {
                        ids.add(toLong(raw));
                    }
                }
                effectiveSelected = ids;
            }
        }
        List<RequirementMessage> all = messageService.listByConversation(sourceConversationId);
        if (all == null || all.isEmpty()) {
            return List.of();
        }
        if (effectiveSelected == null) {
            return all;
        }
        Set<Long> wanted = new LinkedHashSet<>(effectiveSelected);
        List<RequirementMessage> picked = new ArrayList<>();
        for (RequirementMessage message : all) {
            if (wanted.contains(message.getId())) {
                picked.add(message);
            }
        }
        return picked;
    }

    /** JSONB 反序列化后的数字可能是 Integer；统一转 Long 再比较。 */
    private static Long toLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.valueOf(String.valueOf(value));
    }

    private String buildTranscript(List<RequirementMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (RequirementMessage message : messages) {
            String role = message.getRole() == null ? "unknown" : message.getRole();
            String content = message.getContent() == null ? "" : message.getContent().trim();
            if (content.length() > MESSAGE_CHAR_LIMIT) {
                content = content.substring(0, MESSAGE_CHAR_LIMIT) + "…[已截断]";
            }
            String line = "[" + role + "] " + content + "\n";
            if (sb.length() + line.length() > TRANSCRIPT_CHAR_LIMIT) {
                sb.append("…[后续消息已省略]\n");
                break;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static String extractUrls(String text) {
        Set<String> urls = new LinkedHashSet<>();
        Matcher matcher = URL_PATTERN.matcher(text);
        while (matcher.find()) {
            urls.add(matcher.group());
        }
        return urls.isEmpty() ? "（无）" : String.join("\n", urls);
    }

    private String renderPrompt(String transcript, String urls) throws Exception {
        try (InputStream stream = new ClassPathResource(PROMPT_TEMPLATE_PATH).getInputStream()) {
            String template = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return template.replace("{{TRANSCRIPT}}", transcript).replace("{{URLS}}", urls);
        }
    }

    private Assessment parseAssessed(String output) {
        String json = extractJsonObject(output);
        if (json == null) {
            return Assessment.ambiguous("意图分析返回不可解析，请手动选择", true);
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            String intent = root.path("intent").asText(INTENT_AMBIGUOUS);
            if (!INTENT_MODIFY_REPO.equals(intent) && !INTENT_ANALYZE_REPO.equals(intent)
                    && !INTENT_NO_REPO.equals(intent)) {
                intent = INTENT_AMBIGUOUS;
            }
            double confidence = root.path("confidence").asDouble(0.0);
            List<RepoCandidate> candidates = new ArrayList<>();
            for (JsonNode node : root.path("repoCandidates")) {
                String url = node.path("url").asText("");
                if (!url.isBlank()) {
                    candidates.add(new RepoCandidate(url, node.path("evidence").asText("")));
                }
            }
            String suggested = root.path("suggestedCommand").asText("");
            String why = root.path("why").asText("");

            // 阈值与唯一性：不满足就降级为追问，禁止平台替用户选仓库
            if (INTENT_MODIFY_REPO.equals(intent)) {
                if (confidence < properties.getGitChangeThreshold()) {
                    return new Assessment(INTENT_AMBIGUOUS, candidates, confidence, "",
                            "置信度低于阈值（" + why + "）", false);
                }
                if (candidates.isEmpty()) {
                    return new Assessment(INTENT_AMBIGUOUS, candidates, confidence, "",
                            "识别为修改仓库但未找到仓库地址", false);
                }
                if (candidates.size() > 1) {
                    return new Assessment(INTENT_AMBIGUOUS, candidates, confidence, "",
                            "选中内容包含多个仓库，请指定本次要修改的仓库", false);
                }
                if (suggested.isBlank()) {
                    suggested = "/git-change " + candidates.get(0).url();
                }
            }
            return new Assessment(intent, candidates, confidence, suggested, why, false);
        } catch (Exception e) {
            log.warn("仓库意图分析结果解析失败: err={}, output={}", e.getMessage(), abbreviate(output));
            return Assessment.ambiguous("意图分析返回不可解析，请手动选择", true);
        }
    }

    /** 兼容模型偶尔包 Markdown 代码块或前后缀解释：取第一个 `{` 到最后一个 `}`。 */
    private static String extractJsonObject(String output) {
        if (output == null) {
            return null;
        }
        int start = output.indexOf('{');
        int end = output.lastIndexOf('}');
        return start >= 0 && end > start ? output.substring(start, end + 1) : null;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.replaceAll("\\s+", " ").trim();
        return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 200) + "…";
    }

    /** 单个候选仓库（含原文证据片段，前端可直接展示「为什么认为要改它」）。 */
    public record RepoCandidate(String url, String evidence) {
    }

    /**
     * 分析结论。
     *
     * @param intent           `MODIFY_REPO | ANALYZE_REPO | NO_REPO | AMBIGUOUS`
     * @param repoCandidates   文本中出现的仓库地址（含证据）
     * @param confidence       0~1
     * @param suggestedCommand 建议命令（如 `/git-change <url>`；AMBIGUOUS 时为空串）
     * @param why              一句话理由
     * @param degraded         LLM 失败 / 解析失败 / 无可用 Planner 时 true（前端可按「服务降级」展示）
     */
    public record Assessment(String intent, List<RepoCandidate> repoCandidates, double confidence,
                             String suggestedCommand, String why, boolean degraded) {

        static Assessment ambiguous(String why, boolean degraded) {
            return new Assessment(INTENT_AMBIGUOUS, List.of(), 0.0, "", why, degraded);
        }
    }
}