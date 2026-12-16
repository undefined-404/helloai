package com.helloai.core.planner.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.helloai.core.planner.entity.RequirementConversation;

/**
 * 需求澄清会话薄 CRUD 服务。
 *
 * <p>业务编排（LLM 调用、终稿建任务）统一收口在
 * {@link com.helloai.core.planner.service.RequirementClarifyService}，本服务只提供数据访问。</p>
 */
public interface RequirementConversationService extends IService<RequirementConversation> {

    /**
     * 按「重构派生来源子任务」查当前 ACTIVE 会话（`ADR-008` AD-4 幂等入口）。
     *
     * @param sourceSubTaskId 来源子任务 id
     * @return 命中返回会话；无则 {@code null}
     */
    RequirementConversation findActiveBySourceSubTask(Long sourceSubTaskId);

    /**
     * 按「草案期派生锚」查当前 ACTIVE 会话（`ADR-008` §5 幂等入口）。
     *
     * <p>草案尚未物化成子任务，父锚是 {@code (taskId, draftCode)} 而不是
     * {@code source_sub_task_id}；同一草案重复点「拆出去」时复用同一会话，
     * 不重复建。</p>
     *
     * @param parentTaskId 草案所属任务 id
     * @param draftCode    草案编号
     * @return 命中返回会话；无则 {@code null}
     */
    RequirementConversation findActiveBySourceDraft(Long parentTaskId, String draftCode);

    /**
     * 派生任务被级联取消时关闭它的派生会话（`FINALIZED` → `ABANDONED`）。
     *
     * <p><b>为什么必须关</b>：父任务「拒绝重拆」会把整轮草案作废，并级联取消由这些草案
     * 派生出去的任务。此时派生会话的产出任务已取消、来源草案也已作废，若仍停在
     * {@code FINALIZED}：点「查看任务」跳到已取消的任务，点「重新生成」又因来源草案
     * 不在暂存区而 400——留下一条只能误导的僵尸会话。</p>
     *
     * <p>只动状态、不删消息：会话内容仍是「Y 的需求是怎么形成的」的追溯依据。</p>
     *
     * @param derivedTaskId 被取消的派生任务 id
     * @return true=确实关闭了会话
     */
    boolean abandonByDerivedTask(Long derivedTaskId);

    /**
     * `G-059` 仓库闸门字段定点写入（意图确认 / 绑定仓库 / 预检结果），只写非 null 列。
     *
     * <p>当 {@code gitIntentDecision=YES} 且 {@code gitRepoUrl} 非空时，若会话当前绑定的
     * workspace 所属项目仓库与确认仓库不一致，会顺带清空 {@code workspace_id}（解除绑定），
     * 防止错误工作区被任务继承后跳过自动建档。</p>
     *
     * @return 1 = 成功；0 = 会话不存在或已删除
     */
    int updateGitGate(Long conversationId, String gitIntentDecision,
                      String gitRepoUrl, String gitPreflightJson);

    /**
     * 校验 workspace 可被当前用户绑定（单源，fail-close，只读无副作用）。
     *
     * <p>null 同样非法（400 工作区不存在或已下架…）—— 仅约束「要绑定某个工作区」的调用方；
     * 新建会话路径在调用前以 {@code if (workspaceId != null)} 判空（null = 不绑定）。
     * 非空依次校验：workspace 在线 → project 在线 → project ∈ 当前用户可选集合。</p>
     */
    void validateWorkspaceBindable(Long workspaceId);

    /**
     * GT-14-F2：会话绑定项目工作区（{@code requirement_conversation.workspace_id} 写点之一）。
     *
     * <p>写列共三处，均不旁路 {@code updateById}：① 本方法（校验后
     * {@code updateWorkspaceId}）；② 助理/需求侧新建会话 {@code save}（写前调用
     * {@link #validateWorkspaceBindable}）；③ {@code createTaskFromContext} 转任务复制源会话
     * {@code workspaceId}（服务端内部复制，不调校验）。</p>
     *
     * <p>本方法校验 fail-close：会话归属当前登录用户；{@code workspaceId != null} 时再由
     * {@link #validateWorkspaceBindable(Long)} 校验 workspace/project 在线与当前用户可选集合，
     * 并校验 workspace 所属项目仓库与会话已确认的 {@code git_repo_url} 一致（不一致 400）；
     * {@code workspaceId == null} 表示解除绑定（清空列），不校验 workspace。
     * 只用 owner_id 判归属，不用 createBy（MetaObjectHandler 恒填 "system"，是假守卫）。</p>
     */
    void bindWorkspace(Long conversationId, Long workspaceId);
}
