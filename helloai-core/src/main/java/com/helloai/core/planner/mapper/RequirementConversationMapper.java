package com.helloai.core.planner.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.planner.entity.RequirementConversation;
import org.apache.ibatis.annotations.Param;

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
}
