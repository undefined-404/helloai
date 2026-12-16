package com.helloai.core.planner.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.planner.assistant.entity.AssistantConversationSearchRow;
import com.helloai.core.planner.entity.RequirementConversation;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 需求澄清会话 Mapper。
 */
public interface RequirementConversationMapper extends BaseMapper<RequirementConversation> {

    /**
     * 终稿字段定点写入（含 final_package jsonb 显式 {@code ::jsonb} 转换）。
     *
     * <p>专供 {@code RequirementClarifyServiceImpl} 终稿产出轮使用：不走 updateById
     * 全列覆盖，避免陈旧快照覆盖并发写入的 status / task_id 丢失更新；final_package
     * 以 JSON 字符串参数 + SQL 内显式 {@code ::jsonb} 转换（wrapper set 不套用实体
     * JacksonTypeHandler，PostgreSQL jsonb 列拒绝 character varying 隐式转换）。</p>
     *
     * @param finalPackageJson 终稿需求包 JSON 字符串；null = 不动该列
     * @return 1 = 成功写入；0 = 会话不存在或已删除
     */
    int updateFinalDraftFields(@Param("conversationId") Long conversationId,
                               @Param("finalTitle") String finalTitle,
                               @Param("finalDescription") String finalDescription,
                               @Param("finalPackageJson") String finalPackageJson);

    /**
     * SP-2 / D10：清空终稿三列（门禁把终稿转方案卡时调用，避免旧终稿卡在 UI 上绕过门禁）。
     *
     * <p>只动 {@code final_title / final_description / final_package}，不碰 status / task_id。</p>
     */
    int clearFinalDraftFields(@Param("conversationId") Long conversationId);

    /**
     * `G-059` 仓库闸门字段定点写入：意图确认（YES/NO）/ 绑定仓库 / 预检结果。
     *
     * <p>只写传入的非 null 列，避免整行覆盖并发写入的 status / task_id；
     * {@code preflightJson} 走 SQL 内显式 {@code ::jsonb}（wrapper set 不套 typeHandler）。</p>
     */
    int updateGitGate(@Param("conversationId") Long conversationId,
                      @Param("decision") String decision,
                      @Param("repoUrl") String repoUrl,
                      @Param("preflightJson") String preflightJson);

    /**
     * GT-14-F2：会话绑定项目工作区（{@code workspace_id} 写列共三处，均不旁路 {@code updateById}）：
     * ① {@code bindWorkspace}（校验后调用本方法）；② 助理/需求侧新建会话 {@code save}
     * （写前调 {@code validateWorkspaceBindable}）；③ {@code createTaskFromContext} 转任务复制源会话
     * {@code workspaceId}（服务端内部复制，不调校验）。
     *
     * @return 1 = 成功；0 = 会话不存在或已删除
     */
    int updateWorkspaceId(@Param("conversationId") Long conversationId,
                          @Param("workspaceId") Long workspaceId);

    /**
     * `PA-18` 取存活会话 id 并加行锁（删除事务与助理落库事务的第一条语句）。
     *
     * <p><b>只返回 id 不返回实体</b>：自定义 SQL 返回整实体不会套用 {@code autoResultMap}，
     * jsonb 列（{@code final_package} / {@code git_preflight} / {@code forked_message_ids}）
     * 会因缺少 TypeHandler 而反序列化失败。调用方拿到非 null 后再走 {@code getById} 读明细
     * （同一事务内已持行锁，读到的就是锁内最新版本）。</p>
     *
     * @return 存活（{@code deleted=0}）会话 id；null = 不存在或已删除
     */
    Long selectAliveIdForUpdate(@Param("conversationId") Long conversationId);

    /**
     * `PA-18` 助理会话全文检索（标题或正文 ILIKE）。
     *
     * @param pattern   已转义并加 `%...%` 的 ILIKE 模式
     * @param cursorTime 游标时间；null = 第一页
     * @param cursorId   游标 id；与 cursorTime 同为空或同非空
     * @param limitPlusOne 取 {@code limit + 1} 用于判断 hasMore
     */
    List<AssistantConversationSearchRow> searchAssistantConversations(
            @Param("ownerId") Long ownerId,
            @Param("pattern") String pattern,
            @Param("cursorTime") OffsetDateTime cursorTime,
            @Param("cursorId") Long cursorId,
            @Param("limitPlusOne") int limitPlusOne);

    /** `PA-18` 助理会话最近列表（`q` 空路径，摘要取最后一条消息）。 */
    List<AssistantConversationSearchRow> listRecentAssistantConversations(
            @Param("ownerId") Long ownerId,
            @Param("cursorTime") OffsetDateTime cursorTime,
            @Param("cursorId") Long cursorId,
            @Param("limitPlusOne") int limitPlusOne);

    /** `PA-18` 删除前统计由该会话派生的子需求会话数（仅日志，不拦截）。 */
    long countChildConversations(@Param("conversationId") Long conversationId);
}
