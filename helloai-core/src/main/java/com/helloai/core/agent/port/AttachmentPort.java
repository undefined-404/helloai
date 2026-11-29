package com.helloai.core.agent.port;

import java.util.List;

/**
 * 产物附件端口 —— 消费方 {@code agent} 定义、提供方 {@code task} 实现（CODE_STYLE §7.2 端口反转）。
 *
 * <p><b>为什么是不透明命令端口（§16.8）</b>：{@code AttachmentService#register} 并非单纯落库，
 * 而是「子任务存在性校验 → 归属校验（{@code agentId == assignedAgentId}）→ 地址合法性/对象存在性
 * 校验 → 同子任务同名 ACTIVE 旧版批量去活 → 插入」的**整体事务**。这些判定属于**持有附件状态的
 * {@code task} 域**，消费方只表达「登记这个产物」的意图、不参与任何判定，故整个动作以
 * **单方法不透明暴露**，不得对半拆开（拆开会把事务边界与判定一起撕开）。</p>
 *
 * <p><b>归属判据</b>：消费方 {@code agent} <b>低于</b>提供方 {@code task}，端口落消费方
 * {@code agent.port}；提供方适配器的 {@code task → agent} 依赖属 <b>顺向合法</b>。</p>
 *
 * <p><b>为什么 {@code register} 返回主键而非实体</b>：全部消费方（{@code ExecutionArtifactServiceImpl}、
 * {@code McpToolServiceImpl}）都只取新附件 ID。契约按实际需要收敛为 {@code Long}，
 * 避免把 task 实体漏进 agent 侧；需要更多字段时按下述「字段按需增长」补只读方法。</p>
 *
 * <p><b>字段按需增长（W7 兑现）</b>：W6 建端口时只声明了 {@code register}（返回主键）；
 * W7 出现「详情下发 / 上游产出装载」消费方，确实需要附件的名称、类型、大小、状态与可读性，
 * 于是按需补 {@link #listActive(Long)} 返回 {@link AttachmentRef} 快照 +
 * {@link #loadContent(Long)} 读字节。<b>读与写同属一个附件端口、不复用两个文件</b>——
 * 端口「扩方法」不新增适配器文件，`task->agent` 前向计数不额外上涨（W5 已固化的经验）。</p>
 */
public interface AttachmentPort {

    /**
     * 注册产物附件元数据（归属校验、地址与存在性校验、同名去活、落库整体由提供方完成）。
     *
     * @param agentId    上报/上传的 Agent ID（提供方用它做归属校验）
     * @param subTaskId  目标子任务 ID
     * @param fileName   文件名
     * @param mimeType   MIME 类型（提供方在为空时回退 {@code application/octet-stream}）
     * @param fileSize   文件字节数（提供方在为空时回退 {@code 0}）
     * @param storageUrl 产物存储地址
     * @return 新登记的附件主键
     */
    Long register(Long agentId, Long subTaskId, String fileName, String mimeType,
                  Long fileSize, String storageUrl);

    /**
     * 按子任务读取<b>有效（ACTIVE）</b>附件快照列表（W7 新增）。
     *
     * <p>语义与 {@code AttachmentService#listActive(Long)} 一致：只返回当前有效版本
     * （同名文件至多一条 —— 再次上传会把历史版本置为 INACTIVE），按创建时间<b>倒序</b>；
     * 入参为 {@code null} 表示不限子任务（用方不做此用法，保留原语义）；绝不返回 {@code null}。</p>
     *
     * <p>返回 {@link AttachmentRef}，其中的 {@code contentLoadable} 由提供方在映射时
     * 顺带算好（判定责任留在提供方、消费方零判定，且不暴露 {@code storageUrl}）。</p>
     *
     * @param subTaskId 子任务 ID（{@code null} 表示不限）
     * @return 有效附件快照列表（按创建时间倒序，绝不返回 {@code null}）
     */
    List<AttachmentRef> listActive(Long subTaskId);

    /**
     * 按<b>主任务</b>读取全部有效（ACTIVE）附件快照（`G-034` 剩余项①：任务级列举）。
     *
     * <p><b>为什么需要它</b>：{@link #listActive(Long)} 只看本子任务的产出，而
     * 「把上游/同任务其它子任务的产物注入沙箱交叉验证」（`G-029`）与「审核时看见同任务证据」
     * 都需要跨子任务视野。缺这条通道时，消费方只能靠截断文本猜上游产出了什么。</p>
     *
     * <p><b>越权边界与产品现有口径同源</b>：可见性判据 {@code AttachmentVisibilityPolicy} 的
     * {@code TASK} 分支本就是「根任务 Task-Team 成员可读该任务下任意附件」，故本方法的返回集合
     * <b>等于</b>团队成员的合法读取面、不多一格；不跨任务。</p>
     *
     * @param taskId 主任务 ID（{@code null} ⇒ 空列表，绝不降级为全库）
     * @return 该任务下全部 ACTIVE 附件快照（按创建时间倒序，绝不返回 {@code null}）
     */
    List<AttachmentRef> listActiveByTask(Long taskId);

    /**
     * 读取附件内容字节（仅供 {@code contentLoadable=true} 的平台可读产物，W7 新增）。
     *
     * <p>语义与 {@code AttachmentService#loadContent(Long)} 一致：附件不存在 / 地址不可读 /
     * 文件缺失时抛 {@code BizException}。消费方（上游附件渲染）逐条 try/catch，
     * 单条失败只跳过该条、不阻断整体。</p>
     *
     * @param attachmentId 附件主键
     * @return 文件内容字节
     */
    byte[] loadContent(Long attachmentId);

    /**
     * 按主键取单条附件快照（`G-055` ② 新增）。
     *
     * <p><b>为什么需要它</b>：{@code internal_read_attachment} 一类的工具入参只有
     * {@code attachmentId}，但「这份字节该按文本读还是按媒体处理」<b>必须由 MIME 决定</b>
     * （见 {@code AttachmentContentPolicy.isTextual/isMedia}）。没有本方法时，工具只能拿到
     * 裸字节然后 {@code new String(bytes, UTF_8)} 无差别解码——图片被解成乱码回给模型，
     * 既污染上下文又让模型看不到真正的图（`G-055` ② 的成因）。</p>
     *
     * <p><b>为什么不直接暴露 {@code Attachment} 实体</b>：同 {@link AttachmentRef} 的
     * 归属判据（§7.2）——契约落 {@code agent.port}，实体不外泄，{@code task → agent.port}
     * 属顺向合法。</p>
     *
     * <p><b>异常语义</b>：附件不存在返回 {@code null}（不做异常控制流）；调用方自行判空。
     * 状态非 ACTIVE 的附件照常返回快照——「是否可读」由 {@code contentLoadable} 与
     * 各工具自身的归属校验决定，本方法不做二次裁决。</p>
     *
     * @param attachmentId 附件主键（{@code null} ⇒ {@code null}）
     * @return 附件快照；不存在返回 {@code null}
     */
    AttachmentRef findRef(Long attachmentId);
}
