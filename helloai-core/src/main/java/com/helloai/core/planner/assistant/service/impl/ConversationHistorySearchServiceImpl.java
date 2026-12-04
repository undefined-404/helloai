package com.helloai.core.planner.assistant.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.planner.assistant.entity.AssistantConversationSearchRow;
import com.helloai.core.planner.assistant.service.ConversationHistorySearchService;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * {@link ConversationHistorySearchService} 实现（PA-11）。
 *
 * <p>真相源 {@code requirement_message}：按 {@code owner_id} 过滤（PA-1），
 * 「最近工作」两次查询（会话 + 消息）批量取数，避免 N+1；「关键词检索」用
 * {@code LIKE} 组合（一期）。</p>
 */
@Service
@RequiredArgsConstructor
public class ConversationHistorySearchServiceImpl implements ConversationHistorySearchService {

    /** 单条片段上限（字符）。 */
    private static final int SNIPPET_MAX = 400;

    /** 单次检索最多使用的关键词数。 */
    private static final int MAX_TOKENS = 5;

    /** `PA-18` 列表摘要上限（字符）与搜索词上限。 */
    private static final int LIST_SNIPPET_MAX = 200;
    private static final int QUERY_MAX = 100;
    private static final int LIST_LIMIT_DEFAULT = 20;
    private static final int LIST_LIMIT_MAX = 50;

    private final RequirementConversationService conversationService;
    private final RequirementMessageService messageService;
    private final RequirementConversationMapper conversationMapper;

    @Override
    public List<HistoryHit> recentWork(Long ownerId, int limit) {
        if (ownerId == null || limit <= 0) {
            return List.of();
        }
        List<RequirementConversation> conversations = conversationService.lambdaQuery()
                .and(w -> w.isNull(RequirementConversation::getOwnerId)
                        .or().eq(RequirementConversation::getOwnerId, ownerId))
                .orderByDesc(RequirementConversation::getUpdateTime)
                .last("LIMIT " + limit)
                .list();
        if (conversations.isEmpty()) {
            return List.of();
        }
        // 按会话各取最新一条 user 消息（N=limit，通常 5）：避免长会话的近期消息把
        // 其他会话挤出全局 LIMIT 窗口（L-2 修正）。
        List<HistoryHit> hits = new ArrayList<>();
        for (RequirementConversation c : conversations) {
            RequirementMessage m = messageService.lambdaQuery()
                    .eq(RequirementMessage::getConversationId, c.getId())
                    .eq(RequirementMessage::getRole, "user")
                    .orderByDesc(RequirementMessage::getSeq)
                    .last("LIMIT 1")
                    .one();
            if (m != null) {
                hits.add(new HistoryHit(c.getId(), c.getTitle() == null ? "" : c.getTitle(),
                        m.getRole(), truncate(m.getContent()), m.getCreateTime()));
            }
        }
        return hits;
    }

    @Override
    public List<HistoryHit> search(Long ownerId, String query, int limit) {
        if (ownerId == null || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        List<String> tokens = tokens(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        var wrapper = messageService.lambdaQuery()
                .eq(RequirementMessage::getOwnerId, ownerId);
        wrapper.and(w -> {
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) {
                    w.or();
                }
                w.like(RequirementMessage::getContent, tokens.get(i));
            }
        });
        List<RequirementMessage> rows = wrapper
                .orderByDesc(RequirementMessage::getCreateTime)
                .last("LIMIT " + limit)
                .list();
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> conversationIds = rows.stream().map(RequirementMessage::getConversationId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> titleById = conversationIds.isEmpty() ? Map.of()
                : conversationService.listByIds(conversationIds).stream()
                        .collect(Collectors.toMap(RequirementConversation::getId,
                                c -> c.getTitle() == null ? "" : c.getTitle(), (a, b) -> a));
        return rows.stream()
                .map(m -> new HistoryHit(m.getConversationId(), titleById.get(m.getConversationId()),
                        m.getRole(), truncate(m.getContent()), m.getCreateTime()))
                .toList();
    }

    @Override
    public AssistantConversationPage searchConversations(Long ownerId, String query, String cursor, Integer limit) {
        if (ownerId == null) {
            return new AssistantConversationPage(List.of(), null, false);
        }
        int size = clampLimit(limit);
        Cursor decoded = decodeCursor(cursor);
        String q = normalizeQuery(query);
        List<AssistantConversationSearchRow> rows;
        if (q.isEmpty()) {
            rows = conversationMapper.listRecentAssistantConversations(
                    ownerId, decoded == null ? null : decoded.time(),
                    decoded == null ? null : decoded.id(), size + 1);
        } else {
            String pattern = "%" + escapeLike(q) + "%";
            rows = conversationMapper.searchAssistantConversations(
                    ownerId, pattern, decoded == null ? null : decoded.time(),
                    decoded == null ? null : decoded.id(), size + 1);
        }
        boolean hasMore = rows.size() > size;
        List<AssistantConversationSearchRow> pageRows = hasMore ? rows.subList(0, size) : rows;
        List<AssistantConversationHit> items = pageRows.stream()
                .map(ConversationHistorySearchServiceImpl::toHit)
                .toList();
        String nextCursor = null;
        if (hasMore && !pageRows.isEmpty()) {
            AssistantConversationSearchRow last = pageRows.get(pageRows.size() - 1);
            if (last.getUpdateTime() != null && last.getId() != null) {
                nextCursor = encodeCursor(last.getUpdateTime(), last.getId());
            }
        }
        return new AssistantConversationPage(items, nextCursor, nextCursor != null);
    }

    private static AssistantConversationHit toHit(AssistantConversationSearchRow row) {
        return new AssistantConversationHit(
                row.getId(),
                row.getTitle() == null ? "" : row.getTitle(),
                row.getUpdateTime(),
                listSnippet(row.getSnippet()),
                row.getMatchType());
    }

    private static int clampLimit(Integer limit) {
        if (limit == null) {
            return LIST_LIMIT_DEFAULT;
        }
        return Math.max(1, Math.min(limit, LIST_LIMIT_MAX));
    }

    /** trim + 截断；返回空串表示走最近列表路径。按码点截断，避免切断代理对（emoji）。 */
    static String normalizeQuery(String query) {
        if (query == null) {
            return "";
        }
        return truncateByCodePoints(query.trim(), QUERY_MAX);
    }

    /** ILIKE 字面量转义：反斜杠、百分号、下划线。PostgreSQL LIKE 默认转义符即反斜杠。 */
    static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    static String encodeCursor(OffsetDateTime time, Long id) {
        String payload = time.toString() + "|" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 解码失败抛 400（不静默退回第一页，避免翻页被悄悄重置）。 */
    static Cursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            int split = payload.lastIndexOf('|');
            if (split <= 0 || split >= payload.length() - 1) {
                throw new IllegalArgumentException("missing separator");
            }
            OffsetDateTime time = OffsetDateTime.parse(payload.substring(0, split));
            Long id = Long.valueOf(payload.substring(split + 1));
            return new Cursor(time, id);
        } catch (RuntimeException e) {
            throw new BizException(400, "分页游标无效");
        }
    }

    private static String listSnippet(String content) {
        if (content == null) {
            return "";
        }
        String normalized = content.replaceAll("\\s+", " ").trim();
        return truncateByCodePoints(normalized, LIST_SNIPPET_MAX);
    }

    /** 按码点截断：`substring` 按 UTF-16 单元切会留下半个代理对。 */
    static String truncateByCodePoints(String value, int maxCodePoints) {
        if (value.codePointCount(0, value.length()) <= maxCodePoints) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints));
    }

    /** 游标载荷：ISO-8601 时间（含纳秒，避免同毫秒行被跳过）+ 会话 id。 */
    static record Cursor(OffsetDateTime time, Long id) {
    }

    /** 问题切词：按空白与中英文标点切分，取长度 ≥2 的前 {@value #MAX_TOKENS} 个。 */
    static List<String> tokens(String query) {
        String[] parts = query.split("[\\s,，。！？;；:：\\n\\r\\t]+");
        List<String> tokens = new ArrayList<>();
        for (String part : parts) {
            String token = part.trim();
            if (token.length() >= 2 && !tokens.contains(token)) {
                tokens.add(token);
            }
            if (tokens.size() >= MAX_TOKENS) {
                break;
            }
        }
        if (tokens.isEmpty() && query.trim().length() >= 2) {
            tokens.add(query.trim());
        }
        return tokens;
    }

    private static String truncate(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= SNIPPET_MAX ? content : content.substring(0, SNIPPET_MAX) + "...";
    }
}