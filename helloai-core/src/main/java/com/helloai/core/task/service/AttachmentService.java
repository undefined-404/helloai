package com.helloai.core.task.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.helloai.common.base.BizException;
import com.helloai.core.task.entity.Attachment;
import com.helloai.core.task.port.AttachmentView;

import java.util.List;

/**
 * 附件服务 — 管理 SubTask 的产物附件元数据。
 * 平台可直读 local:// 与 minio:// 两类产物（附件物化存储与对象存储
 * 均经 {@link #loadContent(Long)} 直接读取内容供流式下载与证据核验）。
 */
public interface AttachmentService extends IService<Attachment> {

    /**
     * 注册产物附件元数据。
     * 仅允许对归属于 agentId 的 SubTask 上传附件。
     */
    Attachment register(Long agentId, Long subTaskId,
                        String fileName, String mimeType, Long fileSize,
                        String storageUrl);

    /**
     * 平台主体写入附件（`ADR-008` §15「报告回挂」专用）。
     *
     * <p>与 {@link #register} 的差别只有两点：<b>不校验 agent 归属</b>（平台以系统身份写），
     * {@code uploaderAgentId} 留空表示非 Agent 上传；其余（同名旧版去活、可见性默认 {@code TASK}、
     * 存储地址校验）完全同口径。内容由本方法落存储，调用方只传字节。</p>
     *
     * <p>为什么不复用 {@code register}：它的归属校验是 Agent 通道的安全边界，
     * 平台侧没有 agentId 可传；把校验拆成可选参数会让两个通道共用一条弱判据。</p>
     *
     * @param subTaskId 目标子任务（回挂时为父 SubTask）
     * @param fileName  文件名（同名 ACTIVE 旧版会被去活）
     * @param mimeType  媒体类型（null 回落 text/markdown）
     * @param content   文件内容
     * @param ownerName 存储归属目录名（null/空白回落 {@code system}）
     */
    Attachment registerSystem(Long subTaskId, String fileName, String mimeType,
                              byte[] content, String ownerName);

    /**
     * 按子任务 ID 查询附件列表（按创建时间倒序）。
     *
     * <p>{@code subTaskId} 为空时返回所有附件；逻辑删除由 {@code @TableLogic}
     * 自动过滤。含全部状态（ACTIVE/INACTIVE/DELETED），供附件管理页
     * 历史版本回查使用。</p>
     *
     * @param subTaskId 可选子任务 ID 过滤；null 表示不限
     * @return 附件列表（绝不返回 null）
     */
    List<Attachment> list(Long subTaskId);

    /**
     * 按子任务 ID 查询<b>指定 agent 可读</b>的附件列表（按创建时间倒序）。
     *
     * <p>与 {@link #list(Long)} 同源，但逐条经
     * {@code AttachmentVisibilityPolicy} 过滤：同一子任务下的附件可能具有不同
     * {@code visibility}，故"A 可见、B 不可见"必须在<b>行粒度</b>上剔除，
     * 而非整表放行或整表 403。</p>
     *
     * <p><b>为什么读端可见性判定放在 Service 而不是 Controller</b>（§8.1）：
     * Controller 只应依赖 Service 契约，可见性判据属业务规则（§8.2），
     * 且将来 MCP 读取工具等通道需要同一判据。故收敛在此，
     * Controller 不再直接 import {@code task.policy}。</p>
     *
     * @param subTaskId 子任务 ID（null 表示不限）
     * @param agentId   请求 Agent ID（{@code null} 时按不可读处理，返回空列表）
     * @return 该 agent 可读的附件列表（绝不返回 null）
     */
    List<Attachment> listReadable(Long subTaskId, Long agentId);

    /**
     * 「我的产物」execution 源（PA-5）：某用户名下任务的<b>有效</b>附件。
     *
     * <p>借道 {@code sub_task.task_id → task.owner_id = 当前用户} 推导归属（计划 §9 D1 直滤，
     * 详见 {@code MyArtifactsQueryService}）；只取 {@code ACTIVE}，同名多版本不与聚合展示。
     * 返回行已回填 {@code taskId/taskTitle/subTaskTitle}。</p>
     *
     * @param ownerId 当前用户 id（非空）
     * @param limit   单次上限
     * @return 该用户名下任务的活跃附件（绝不返回 null）
     */
    List<Attachment> listActiveByTaskOwner(Long ownerId, int limit);

    /**
     * 校验指定 agent 可读该附件；不可读抛 {@link BizException}(403)。
     *
     * <p>判据唯一来源为 {@code AttachmentVisibilityPolicy}（"声明范围 × 任务成员关系"），
     * 本方法只做"判定 → 转异常"的收口，不复制任何判定逻辑。传入已加载的实体而非
     * {@code id}，避免调用方为做校验再查一次库。</p>
     *
     * <p><b>调用方约定</b>：仅 Agent 通道需要调用；平台账号 / 无主体请求由管理侧鉴权覆盖
     * （通道判定属 HTTP 关注点，留在 Controller）。</p>
     *
     * @param attachment 已加载的附件实体
     * @param agentId    请求 Agent ID
     * @throws BizException 不可读时抛 403
     */
    void assertReadable(Attachment attachment, Long agentId);

    /**
     * 校验指定 agent 可<b>删除</b>该附件；不可删抛 {@link BizException}(403)。
     *
     * <p>判据唯一来源为 {@code AttachmentVisibilityPolicy#canDelete}（仅上传者），
     * 本方法只做「判定 → 转异常」的收口。删除判据<b>比读判据更严</b>：
     * 读侧允许 TASK 团队成员互通，删除<b>只认上传者</b>，避免同任务他人互删产出。</p>
     *
     * <p><b>调用方约定</b>：仅 Agent 通道需要调用；平台账号 / 无主体请求由管理侧鉴权覆盖
     * （通道判定属 HTTP 关注点，留在 Controller）。</p>
     *
     * @param attachment 已加载的附件实体
     * @param agentId    请求 Agent ID
     * @throws BizException 不可删时抛 403
     */
    void assertDeletable(Attachment attachment, Long agentId);

    /**
     * 删除附件（P2 删除通道）：<b>软删</b> DB 行（{@code @TableLogic}）+ 事务提交后
     * best-effort 回收对象存储 + 写入 timeline 事件 {@code attachment_deleted}。
     *
     * <p><b>幂等</b>：附件不存在 / 已逻辑删除时直接返回（不抛 404/500），使外部 Agent 重试安全。</p>
     *
     * <p><b>fail-safe</b>：对象回收失败只记日志，不回滚、不影响删除主结果（留对账兜底）。</p>
     *
     * @param id               附件主键
     * @param requesterAgentId 请求 Agent ID；<b>非 null</b> 时强制「仅上传者可删」（不可删抛 403）；
     *                         {@code null} 表示平台 / 无主体通道，放行（管理侧鉴权覆盖）
     */
    void deleteAttachment(Long id, Long requesterAgentId);

    /**
     * 按子任务 ID 查询有效（ACTIVE）附件列表（按创建时间倒序）。
     *
     * <p>平台可信视角：同名文件每次上传会把历史版本置为 INACTIVE，
     * 因此本方法返回的每个文件名至多一条记录（最新一次上传）。
     * 供自动核验证据检查、上游依赖产出装载、交付物打包等
     * "只认当前有效版本"的场景使用，避免同名多版本污染判定。</p>
     *
     * @param subTaskId 子任务 ID（null 表示不限）
     * @return 有效附件列表（绝不返回 null）
     */
    List<Attachment> listActive(Long subTaskId);

    /**
     * 按<b>任务</b>列出有效（ACTIVE）附件（`G-034` 剩余项①：任务级附件列举）。
     *
     * <p><b>为什么需要它</b>：{@link #listActive(Long)} 以子任务为粒度，而「跨子任务核验」
     * （`G-029`）与「把上游产物注入自己的沙箱交叉验证」都要求<b>看见同任务其它子任务的产出</b>。
     * 没有这个入口，reviewer / 执行者只能靠 {@code internal_get_deps_summary} 的截断文本
     * 去猜上游产出了什么，猜不到就只能 {@code find /} 白跑或凭空重建。</p>
     *
     * <p><b>口径</b>：与 {@link #listActive(Long)} 完全同源（同名多版本只留 ACTIVE、
     * 按创建时间倒序、{@code @TableLogic} 自动过滤逻辑删除），唯一差别是过滤条件从
     * {@code sub_task_id} 换成 {@code sub_task.task_id}。<b>不</b>跨任务（那是越权面）。</p>
     *
     * <p><b>为什么不做成「按子任务集合列举」</b>：调用方（沙箱注入归属判定、deps 附件清单）
     * 拿到的是「本任务有哪些产出」，用任务 ID 表达最直接；按集合表达会让每个调用方
     * 自己先查一遍子任务列表，等于把一段固定查询复制到多处（判据 4）。</p>
     *
     * @param taskId 主任务 ID（{@code null} ⇒ 返回空列表，绝不降级成「全库」）
     * @return 该任务下全部子任务的有效附件（按创建时间倒序，绝不返回 null）
     */
    List<Attachment> listActiveByTask(Long taskId);

    /**
     * 驳回打回时将该子任务全部有效（ACTIVE）附件批量置为 INACTIVE。
     *
     * <p>打回失效语义：自动核验驳回 / 人工驳回打回子任务后，
     * 旧提交的证据不应再作为有效版本参与下次核验、依赖装载或交付物打包；
     * 外部执行 Agent 必须基于驳回意见重新产出并重新上传最新版附件
     * （同名上传自然成为唯一 ACTIVE，不同名则新文件生效、旧文件保持失效）。
     * 历史版本保留在附件表中（状态回查 + 内容直读不受影响）。</p>
     *
     * @param subTaskId 子任务 ID
     */
    void invalidateBySubTask(Long subTaskId);

    /**
     * 全量读取附件行，<b>包含逻辑删除（{@code deleted=1}）的记录</b>，供存储对账巡检
     * 构建"被引用对象"集合。
     *
     * <p>口径必须保守：只要还有任意一行（任意状态、含已逻辑删除）指向某个对象，
     * 该对象就不算孤儿，不得被清理。若只取 {@code deleted=0} 的行，
     * 任务级联删除（{@link com.helloai.core.task.mapper.AttachmentMapper#physicalDeleteByTaskId}
     * 之外的逻辑删除路径）留下的对象会被误判成孤儿而删除。</p>
     *
     * <p>仅供对账巡检使用，业务查询请走 {@link #list}/{@link #listActive}。</p>
     *
     * @return 全部附件行（绝不返回 null）
     */
    List<Attachment> listAllIncludingDeleted();

    /**
     * 按 ID 查询附件；<b>不存在返回 {@code null}</b>（`G-055` ② 新增）。
     *
     * <p><b>与 {@link #getByIdRequired(Long)} 的分工</b>：那个方法用于
     * <b>Controller 直连用户请求</b>的场景——「id 不存在」是用户可见的 404，
     * 由全局异常处理透传是正确形态。本方法用于<b>内部管道</b>（如
     * {@code internal_read_attachment} 判 MIME）：那里「附件不存在」是
     * 一个<b>正常分支</b>（可能被并发删除），用异常表达会让调用方写出
     * {@code catch (BizException)} 的控制流，且把 404 语义（HTTP 协议）泄漏进
     * 领域内部调用。</p>
     *
     * <p><b>为什么不用 {@code listActive(...)} 过滤代替</b>：那是子任务级列举，
     * 调用方只有 {@code attachmentId}、没有 {@code subTaskId}，为查一条要先知道它属于谁
     * ——这正是 {@code G-051} 里「两表主键空间独立、来源必须显式」所警告的推测式查找。</p>
     *
     * @param id 附件主键（{@code null} ⇒ {@code null}）
     * @return 附件实体；不存在返回 {@code null}
     */
    Attachment getByIdOrNull(Long id);

    /**
     * 按 ID 查询附件；不存在时抛 {@link BizException}(404, "附件不存在")，
     * 供 Controller 统一透传给全局异常处理。
     *
     * @param id 附件主键
     * @return 附件实体
     * @throws BizException 当附件不存在
     */
    Attachment getByIdRequired(Long id);

    /**
     * 获取附件存储地址（用于下载重定向）。
     *
     * @param id 附件主键
     * @return 存储 URL；为空或空白时抛 {@link BizException}(500, "附件存储地址不可用")
     * @throws BizException 当附件不存在或存储地址不可用
     */
    String getStorageUrlRequired(Long id);

    /**
     * 判断附件是否可由平台直接读取内容（local:// 或 minio:// 产物）；
     * 不可读时下载链路回退 302 重定向到外部存储地址。
     */
    boolean isContentLoadable(Attachment attachment);

    /**
     * 读取附件内容字节（仅限 {@link #isContentLoadable} 的平台可读产物）。
     *
     * @param id 附件主键
     * @return 文件内容
     * @throws BizException 附件不存在 / 地址不可读 / 文件缺失
     */
    byte[] loadContent(Long id);

    /**
     * 推断浏览器预览所需的 MIME 类型（按 fileName 后缀）。
     * 推断顺序：fileName 后缀 → attachment.mimeType → application/octet-stream。
     * 用于 {@code /previewById/{id}} 端点构造 {@code Content-Type} 响应头。
     *
     * @param attachment 附件实体
     * @return MIME 字符串（含 charset 时一并返回），永不为 null
     */
    String resolveContentType(Attachment attachment);

    /**
     * 判断附件是否可在浏览器内联预览。
     * 判定规则：必须能被平台直读（{@link #isContentLoadable}），
     * 且 MIME 命中预览白名单（text/* / image/* / application/pdf / json / xml），
     * 且文件大小不超过实现类内部的预览大小阈值（5 MiB）。
     *
     * @param attachment 附件实体
     * @return 是否适合浏览器内联预览
     */
    boolean isPreviewable(Attachment attachment);

    // ── 只读快照（RM5 批 4）：供 review 域消费，避免其 import task.entity ──

    /** 启用态附件的只读快照（顺序与 {@link #listActive} 一致；{@code contentLoadable} 由提供方派生，W11）。 */
    List<AttachmentView> listActiveViews(Long subTaskId);

    /**
     * 该子任务<b>当前轮次</b>（与 {@code attachment.round} 同一口径、同一事实源）。
     *
     * <p><b>为什么由 task 域提供而不是让 review 自己算</b>（`G-054` / §7.2 端口反转）：
     * 轮次 = {@code round_base + rework_count + 1}，两个计数器都在 {@code sub_task} 上，
     * {@code SubTaskView} 只带了 {@code reworkCount}。若 review 自己凑，
     * 就必须给快照加 {@code roundBase} 字段（37 处构造点）并重演一遍换算——
     * 这正是「同一事实两个推导点」的老病（判据 4）。提供方算、消费方直接用。</p>
     *
     * @param subTaskId 子任务 ID
     * @return 当前轮次，恒 ≥ 1；子任务不存在按首轮（不抛）
     */
    int currentRound(Long subTaskId);
}
