package com.helloai.core.planner.service;

import com.helloai.core.planner.service.RequirementClarifyService.ChatStreamEvent;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifySelection;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 澄清会话的 <b>SSE 流式面</b>接口（RM9-c 从 {@link RequirementClarifyService} 实现类拆出的职责契约，
 * 与同步链零耦合）。
 *
 * <p>实现见 {@code com.helloai.core.planner.service.impl.ClarifyStreamServiceImpl}。
 * 事件协议：token（主回复增量块）→ done（落库完成，[DONE]）/ error（任意失败，用户消息可能
 * 已落库，可走 {@link RequirementClarifyService#retryRound(Long)} 重试）。</p>
 */
public interface ClarifyStreamService {

    /**
     * 流式对话轮（Chat SSE）：与同步 sendMessage 同语义的前置（校验 / 落 user 消息并 round+1 /
     * 意图决策 / 三态搜索），仅主回复 LLM 调用走 token 增量流；任何异常统一转 {@code error} 事件。
     *
     * @return token 增量事件流，恒以 {@link ChatStreamEvent.Type#DONE} 或
     *         {@link ChatStreamEvent.Type#ERROR} 收尾
     */
    Flux<ChatStreamEvent> streamRound(Long conversationId, String message, List<ClarifySelection> selections);

    /**
     * 流式轮次 + 本轮参与的附件集（`ATT-3` 前端勾选）。
     *
     * @param attachmentIds 用户勾选的附件 id；null/空 = 未指定，回落模型判定
     */
    default Flux<ChatStreamEvent> streamRound(Long conversationId, String message,
                                              List<ClarifySelection> selections, List<Long> attachmentIds) {
        return streamRound(conversationId, message, selections);
    }

    /**
     * 流式新建会话并跑首轮（Chat SSE）：<b>新会话首条消息</b>的流式入口。
     *
     * <p><b>为什么需要</b>：前端新会话走同步 {@code create}——该接口要跑完
     * 「意图决策 + 联网搜索（21.5s）+ 完整 LLM 生成」才一次性返回，用户全程只看到
     * 「思考中」占位，既无打字机也无思考过程。本接口把「建会话」与「跑首轮」拆开后，
     * 新会话与老会话走同一条流式通道。</p>
     *
     * <p>事件序：首帧必为 {@link ChatStreamEvent.Type#SESSION}（data=会话 id，前端据此在
     * done 后拉 detail 收敛），随后与 {@link #streamRound} 完全一致。</p>
     *
     * @return session + token/reasoning 增量事件流，恒以 DONE 或 ERROR 收尾
     */
    Flux<ChatStreamEvent> streamCreate(String message, Long plannerAgentId, Boolean webSearchEnabled);

    /**
     * 同上，并在建会时认领 {@code clientToken} 名下的临时附件（默认退化为不认领）。
     *
     * @param clientToken 前端生成的新会话临时标识（可空）
     */
    default Flux<ChatStreamEvent> streamCreateWithClientToken(String message, Long plannerAgentId,
                                                              Boolean webSearchEnabled, String clientToken,
                                                              List<Long> attachmentIds) {
        return streamCreate(message, plannerAgentId, webSearchEnabled);
    }

    /**
     * 同上，并支持新会话绑定项目工作区（默认委托旧 5 参，忽略 workspaceId）。
     *
     * @param workspaceId 仅新建会话消费；null = 不绑定，非空由服务端按单源校验复核
     */
    default Flux<ChatStreamEvent> streamCreateWithClientToken(String message, Long plannerAgentId,
                                                              Boolean webSearchEnabled, String clientToken,
                                                              List<Long> attachmentIds, Long workspaceId) {
        return streamCreateWithClientToken(message, plannerAgentId, webSearchEnabled, clientToken,
                attachmentIds);
    }

    default Flux<ChatStreamEvent> streamCreate(String message, Long plannerAgentId, Boolean webSearchEnabled,
                                               String clientToken) {
        return streamCreate(message, plannerAgentId, webSearchEnabled);
    }
}
