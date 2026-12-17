// 后端 API 路径常量收口（对照 CODE_STYLE §10.2 路由风格）。
// 所有 api/*.ts 一律引用本文件，禁止内联路径字符串。

/** 路径参数编码：LongId 传 string 防 JS Number 精度丢失；冒号等特殊字符 encodeURIComponent。 */
const enc = (s: string | number) => encodeURIComponent(String(s))

export const paths = {
  auth: {
    login: '/auth/login',
    logout: '/auth/logout',
    changePassword: '/auth/changePassword',
    me: '/auth/me',
    /** 自助注册（BASE-4.5；是否开放由后端 sys_config.auth.register.enabled 门控） */
    register: '/auth/register'
  },
  tasks: {
    list: '/tasks/list',
    getById: (id: string | number) => `/tasks/getById/${enc(id)}`,
    // 实际参与成员（task_agent_member）
    members: (id: string | number) => `/tasks/getById/${enc(id)}/members`,
    create: '/tasks',
    update: (id: string | number) => `/tasks/updateById/${enc(id)}`,
    republish: (id: string | number) => `/tasks/republishById/${enc(id)}`,
    relatedCounts: (id: string | number) => `/tasks/listRelatedCountsByTaskId/${enc(id)}`,
    // 级联删除: 需 confirmTitle body 确认（DELETE 带 body 不符合语义，特例用 POST）
    deleteById: (id: string | number) => `/tasks/deleteById/${enc(id)}`,
    updateStatusById: (id: string | number) => `/tasks/updateStatusById/${enc(id)}`,
    plan: (id: string | number) => `/tasks/planById/${enc(id)}`,
    planDrafts: (id: string | number) => `/tasks/findPlanByTaskId/${enc(id)}`,
    confirmPlan: (id: string | number) => `/tasks/confirmPlanByTaskId/${enc(id)}`,
    rejectPlan: (id: string | number) => `/tasks/rejectPlanByTaskId/${enc(id)}`,
    downloadDeliverables: (id: string | number) => `/tasks/downloadDeliverablesByTaskId/${enc(id)}`,
    finalReport: (id: string | number) => `/tasks/findFinalReportByTaskId/${enc(id)}`,
    generateFinalReport: (id: string | number) => `/tasks/generateFinalReportByTaskId/${enc(id)}`,
    rollbackFinalReport: (id: string | number) => `/tasks/rollbackFinalReportByTaskId/${enc(id)}`,
    iterations: (id: string | number) => `/tasks/findTaskIterationsByTaskId/${enc(id)}`,
    backfillIterations: '/tasks/backfillTaskIterations',
    // TD-16d-4 d-3b-2 草案写路径按位置编号定位：code 只在任务内唯一，必须带 taskId
    updateDraftByCode: (taskId: string | number, code: string) =>
      `/tasks/updateDraftByCode/${enc(taskId)}/${enc(code)}`,
    // ADR-008 §5：草案派生为独立任务 Y（幂等；草案本身不变）
    deriveDraftByCode: (taskId: string | number, code: string) =>
      `/tasks/deriveDraftByCode/${enc(taskId)}/${enc(code)}`,
    // ADR-008 §5 对话版：草案「拆出去」先开派生会话，终稿确认后才建 Y
    draftDeriveSession: (taskId: string | number, code: string) =>
      `/tasks/draftDeriveSession/${enc(taskId)}/${enc(code)}`,
    regenerateDraftByCode: (taskId: string | number, code: string) =>
      `/tasks/regenerateDraftByCode/${enc(taskId)}/${enc(code)}`,
    // SP-16 草案评审人工收尾：单条删除（批内减法）/ 整批重新自检（只跑规则闸）
    deleteDraftByCode: (taskId: string | number, code: string) =>
      `/tasks/deleteDraftByCode/${enc(taskId)}/${enc(code)}`,
    recheckPlanDrafts: (taskId: string | number) => `/tasks/recheckPlanDrafts/${enc(taskId)}`,
    // 方案审阅待拍板：决策 / 显式假设写回并重新自检
    planDecisions: (taskId: string | number) => `/tasks/${enc(taskId)}/decisions`,
    // GT-14-F2：人工释放工作区租约（原因必填）
    releaseWorkspaceLease: (id: string | number) => `/tasks/workspaceLease/releaseById/${enc(id)}`,
    // GT-15/B4-3 + GT-16b：任务 Git 交付面板（读四区 / 人工验收 / 人工驳回）
    gitDelivery: (id: string | number) => `/tasks/${enc(id)}/git-delivery`,
    subTaskGitDelivery: (id: string | number) => `/sub-tasks/${enc(id)}/git-delivery`,
    deliveryAccept: (id: string | number) => `/tasks/${enc(id)}/delivery/accept`,
    deliveryReject: (id: string | number) => `/tasks/${enc(id)}/delivery/reject`,
    deliveryRerun: (id: string | number) => `/tasks/${enc(id)}/delivery/rerun`
  },
  // GT-14-F2：工作台可选项目（只读，仅登录）
  projects: {
    selectable: '/projects/selectable'
  },
  planDrafts: {
    // AD-5a-3：暂存区草案列表（草案 id 空间与 sub_task 分离；空列表时调用方回落旧接口）
    listByTask: (taskId: string | number) => `/plan-drafts/listByTaskId/${enc(taskId)}`,
    // RT-8：草案页只读 Plan / 覆盖 / PlanCheck 摘要（不触发拆解）
    review: (taskId: string | number) => `/plan-drafts/review/${enc(taskId)}`
  },
  subTasks: {
    list: '/sub-tasks/list',
    getById: (id: string | number) => `/sub-tasks/getById/${enc(id)}`,
    // MA-1 执行结果结构化契约：只读，返回 { format, markdown|parts, sections, truncated }
    getExecutionResult: (id: string | number) => `/sub-tasks/getExecutionResultById/${enc(id)}`,
    // G-010 草案人工修订：确认前编辑技能指派与执行约束（仅暂存区草案可编辑）
    // TD-9 单条草案重生成（同步等待 LLM，原草案不被破坏）
    create: '/sub-tasks',
    batch: '/sub-tasks/batch',
    timeline: (id: string | number) => `/sub-tasks/listTimelineBySubTaskId/${enc(id)}`,
    conversation: (id: string | number) => `/sub-tasks/listConversationBySubTaskId/${enc(id)}`,
    redispatchDeadLetter: (id: string | number) => `/sub-tasks/redispatchDeadLetterById/${enc(id)}`,
    redispatchInProgress: (id: string | number) => `/sub-tasks/redispatchInProgressById/${enc(id)}`,
    reassign: (id: string | number) => `/sub-tasks/reassignById/${enc(id)}`,
    changeStatus: '/sub-tasks/changeStatus',
    claim: (id: string | number) => `/sub-tasks/claimById/${enc(id)}`,
    start: (id: string | number) => `/sub-tasks/startById/${enc(id)}`,
    submit: (id: string | number) => `/sub-tasks/submitById/${enc(id)}`,
    block: (id: string | number) => `/sub-tasks/blockById/${enc(id)}`,
    mine: '/sub-tasks/listMine',
    available: '/sub-tasks/listAvailable',
    pause: (id: string | number) => `/sub-tasks/pauseById/${enc(id)}`,
    resume: (id: string | number) => `/sub-tasks/resumeById/${enc(id)}`,
    // ADR-008 §12 执行期重构：入口 / 四要素编辑 / 回派发（回派发前跑确定性 G5）
    enterRestructuring: (id: string | number) => `/sub-tasks/enterRestructuringById/${enc(id)}`,
    updateRestructure: (id: string | number) => `/sub-tasks/updateRestructureById/${enc(id)}`,
    applyRestructure: (id: string | number) => `/sub-tasks/applyRestructureById/${enc(id)}`,
    // ADR-008 §13 执行期「拆出去当主任务」：开派生会话（四段上下文），定稿即建 Y
    restructureSession: (id: string | number) => `/sub-tasks/restructureSessionById/${enc(id)}`
  },
  // G-006：agent_event 读侧端点（Replay 轨迹 / Audit 分页），Controller: AgentEventController
  agentEvents: {
    traceByRunId: (runId: string) => `/agent-events/traceByRunId/${enc(runId)}`,
    // 任务维度入口（免传 runId，service 内部按 ADR-001 §3.1 规则推导）
    traceByTaskId: (taskId: string | number) => `/agent-events/traceByTaskId/${enc(taskId)}`,
    // 子任务维度聚焦过滤（单子任务 Turn/Step 轨迹）
    traceBySubTaskId: (subTaskId: string | number) => `/agent-events/traceBySubTaskId/${enc(subTaskId)}`,
    pageAuditByTaskId: (taskId: string | number) => `/agent-events/pageAuditByTaskId/${enc(taskId)}`
  },
  agents: {
    list: '/agents/list',
    // 可指派执行者候选（改派/认领/死信重派选择器数据源）：EXECUTOR + ACTIVE，内部 LLM 恒可用、外部需在线
    listAssignableExecutors: '/agents/listAssignableExecutors',
    listAvailableModels: '/agents/listAvailableModels',
    getById: (id: string | number) => `/agents/getById/${enc(id)}`,
    register: '/agents/register',
    skillOptions: (modelType: string) => `/admin/llm-providers/getSkillOptionsByModelType/${enc(modelType)}`,
    adminList: '/admin/agents/list',
    adminDetail: (id: string | number) => `/admin/agents/getById/${enc(id)}`,
    updateProfile: (id: string | number) => `/admin/agents/updateById/${enc(id)}`,
    updateStatus: (id: string | number) => `/admin/agents/updateStatusById/${enc(id)}`,
    resetKey: (id: string | number) => `/admin/agents/resetKeyById/${enc(id)}`,
    relatedCounts: (id: string | number) => `/admin/agents/listRelatedCountsByAgentId/${enc(id)}`,
    deleteById: (id: string | number) => `/admin/agents/deleteById/${enc(id)}`,
    scoreLogs: (id: string | number) => `/admin/agents/listScoreLogsByAgentId/${enc(id)}`,
    activityLogs: (id: string | number) => `/admin/agents/listActivityLogsByAgentId/${enc(id)}`,
    onboarding: (id: string | number) => `/admin/agents/getOnboardingContentByAgentId/${enc(id)}`,
    // 技能包 zip 下载（SKILL.md + scripts/ 整体交付）
    skillZip: (id: string | number) => `/admin/agents/getMySkillZipByAgentId/${enc(id)}`
  },
  skills: {
    // 平台技能包目录（REF-1.2c）：元数据来自 md frontmatter，label 由服务端派生。
    // 注意与 agents.skillZip（Agent 角色接入手册 ZIP）区分——两者不是一件事。
    catalog: '/skills/catalog',
    // 需求对话「＋→技能」可选清单：只含能在沙箱里产出文件的技能包，
    // 权限面是 conversation:add（不是 skill:view），普通需求方也能拉到。
    chatOptions: '/skills/chat-options'
  },
  setup: {
    getStatus: '/setup/getStatus',
    initialize: '/setup/initialize'
  },
  admin: {
    config: '/admin/config',
    configByKey: (key: string) => `/admin/config/getByKey/${enc(key)}`,
    configUpdateByKey: (key: string) => `/admin/config/updateByKey/${enc(key)}`,
    configBatch: '/admin/config/batch',
    // GET=脱敏状态探针 / PUT=保存，同路径按方法区分（不拆两个键，防字面量漂移）
    webSearchApiKey: '/admin/config/webSearchApiKey',
    verifyWebSearchApiKey: '/admin/config/verifyWebSearchApiKey',
    // 旧平台 Provider 端点（保留兼容 verify 脚本）
    platformProviders: '/admin/platform/providers/list',
    platformProviderApiKey: (provider: string) => `/admin/platform/providers/saveApiKeyByProvider/${enc(provider)}`,
    platformProviderSettings: (provider: string) => `/admin/platform/providers/saveSettingsByProvider/${enc(provider)}`,
    // 新方案B LLM Provider 端点
    llmProviders: '/admin/llm-providers/list',
    llmProviderById: (id: string | number) => `/admin/llm-providers/getById/${enc(id)}`,
    llmProviderCreate: '/admin/llm-providers',
    llmProviderUpdate: (id: string | number) => `/admin/llm-providers/updateById/${enc(id)}`,
    llmProviderDelete: (id: string | number) => `/admin/llm-providers/deleteById/${enc(id)}`,
    llmProviderToggle: (id: string | number) => `/admin/llm-providers/toggleById/${enc(id)}`,
    llmProviderApiKey: (id: string | number) => `/admin/llm-providers/saveApiKeyById/${enc(id)}`,
    /** 批量粘贴（请求体为纯字符串，可含多把；`G-064` 以最后一把为准）。 */
    llmProviderApiKeys: (id: string | number) => `/admin/llm-providers/saveApiKeysById/${enc(id)}`,
    /** Key 列表（正常只有当前生效的一把，不含密文）。 */
    llmProviderApiKeyList: (id: string | number) => `/admin/llm-providers/listApiKeysByProviderId/${enc(id)}`,
    /** 删除（软删）。 */
    llmProviderApiKeyDelete: (id: string | number, credentialId: string | number) => `/admin/llm-providers/deleteApiKeyByProviderIdAndCredentialId/${enc(id)}/${enc(credentialId)}`,
    llmProviderVerifyApiKey: (id: string | number) => `/admin/llm-providers/verifyApiKeyById/${enc(id)}`,
    llmProviderModels: (id: string | number) => `/admin/llm-providers/listModelsByProviderId/${enc(id)}`,
    llmProviderModelCreate: (id: string | number) => `/admin/llm-providers/addModelByProviderId/${enc(id)}`,
    llmProviderModelsSaveAll: (id: string | number) => `/admin/llm-providers/saveAllModelsByProviderId/${enc(id)}`,
    llmProviderModelDelete: (id: string | number, name: string) => `/admin/llm-providers/deleteModelByProviderIdAndName/${enc(id)}/${enc(name)}`,
    llmProviderModelToggle: (id: string | number, name: string) => `/admin/llm-providers/toggleModelByProviderIdAndName/${enc(id)}/${enc(name)}`,
    llmProviderModelSetDefault: (id: string | number, name: string) => `/admin/llm-providers/setDefaultModelByProviderIdAndName/${enc(id)}/${enc(name)}`,
    // G-061/LP-6 厂商预设目录（九宫格数据源，provider-preset.json 单源下发）
    llmProviderPresets: '/admin/llm-providers/presets',
    // G-061/LP-1 发现 Provider 候选模型（POST {baseUrl}/v1/models，不落库）
    llmProviderDiscoverModels: (id: string | number) => `/admin/llm-providers/discoverModels/${enc(id)}`,
    prompts: '/admin/prompts',
    promptById: (id: string | number) => `/admin/prompts/getById/${enc(id)}`,
    promptDefault: '/admin/prompts/getDefaultByRole',
    promptUpdate: (id: string | number) => `/admin/prompts/updateById/${enc(id)}`,
    promptDelete: (id: string | number) => `/admin/prompts/deleteById/${enc(id)}`,
    promptCompose: '/admin/prompts/compose',
    dutyLeases: '/admin/duty-leases',
    dutyLeasesByAgent: '/admin/duty-leases/listByAgent',
    dutyLeasesOverview: '/admin/duty-leases/getOverview',
    // 质量度量看板三查询端点
    qualityOverview: '/admin/quality/overview',
    qualityAgents: '/admin/quality/agents',
    qualityDashboard: '/admin/quality/dashboard',
    // N-002 Team 组合管理（C2：命名组合 + 槽位填充，展开喂任务白名单）
    teams: '/admin/teams',
    teamById: (id: string | number) => `/admin/teams/${enc(id)}`,
    teamPublish: (id: string | number) => `/admin/teams/${enc(id)}/publish`,
    teamArchive: (id: string | number) => `/admin/teams/${enc(id)}/archive`,
    teamMembers: (id: string | number) => `/admin/teams/${enc(id)}/members`,
    teamMember: (id: string | number, agentId: string | number) => `/admin/teams/${enc(id)}/members/${enc(agentId)}`,
    // G-026 LLM 额度与用量监控：聚合余额快照（读缓存，未命中才实时抓）/ 单家手动刷新
    quotaOverview: '/admin/quota/overview',
    quotaRefresh: (key: string) => `/admin/quota/refresh/${enc(key)}`,
    // G-026 浮球运行期配置（quota:view 保护，避免依赖未绑 ADMIN 的 config:view）
  quotaWidgetConfig: '/admin/quota/widget-config',
  // MiniMax Admin API Key（按量付费余额查询专用，与推理用 API Key 分开）
  quotaMinimaxAdminKey: '/admin/quota/minimax-admin-key'
  },
  activity: {
    list: '/activity/list'
  },
  attachments: {
    list: '/attachments',
    getById: (id: string | number) => `/attachments/getById/${enc(id)}`,
    download: (id: string | number) => `/attachments/downloadById/${enc(id)}`,
    preview: (id: string | number) => `/attachments/previewById/${enc(id)}`
  },
  /** 需求对话附件（会话级，V121）：上传 / 清单 / 删除 / 预览 */
  chatAttachments: {
    upload: '/chat-attachments/upload',
    list: '/chat-attachments',
    deleteById: (id: string | number) => `/chat-attachments/deleteById/${enc(id)}`,
    previewById: (id: string | number) => `/chat-attachments/previewById/${enc(id)}`,
    // 产出型技能生成的产物，走 attachment 语义（浏览器落盘而不是内联渲染）
    downloadById: (id: string | number) => `/chat-attachments/downloadById/${enc(id)}`
  },
  clarifications: {
    create: '/requirement-conversations',
    createClarify: '/requirement-conversations/createClarify',
    send: (id: string | number) => `/requirement-conversations/sendMessageById/${enc(id)}`,
    // S1 Chat SSE 流式发送（fetch 流消费，不走 axios 拦截器）
    streamSend: (id: string | number) => `/requirement-conversations/streamSendById/${enc(id)}`,
    // 新建会话 + 首轮的流式入口（首帧 session 事件回传会话 id）
    streamCreate: '/requirement-conversations/streamCreate',
    retry: (id: string | number) => `/requirement-conversations/retryById/${enc(id)}`,
    // 编辑已发送的用户消息并重跑（对齐 ChatGPT/DeepSeek/Kimi「编辑消息」交互）
    editMessage: (id: string | number, messageId: string | number) =>
      `/requirement-conversations/editMessageById/${enc(id)}/${enc(messageId)}`,
    toClarify: (id: string | number) => `/requirement-conversations/toClarifyById/${enc(id)}`,
    toChat: (id: string | number) => `/requirement-conversations/toChatById/${enc(id)}`,
    // SKX-13：技能执行已改为「提交即返回 + 后台跑」，前端凭 runId 轮询进度
    skillRun: (runId: string | number) => `/requirement-conversations/skillRun/${enc(runId)}`,
    cancelSkillRun: (runId: string | number) => `/requirement-conversations/skillRun/${enc(runId)}/cancel`,
    // A3：打开会话时恢复进度（刷新页面后 runId 已丢，靠会话查最近一条活跃执行）
    activeSkillRun: (conversationId: string | number) =>
      `/requirement-conversations/skillRun/active/${enc(conversationId)}`,
    // PA-3：当前用户活跃的助理身份（读取面，用户置顶→用户→平台置顶→平台→默认兜底）
    assistantProfile: '/requirement-conversations/assistantProfile',
    // PA-5：我的产物聚合读取（会话附件 + 子任务执行产物两源归一，按时间倒序）
    myArtifacts: '/requirement-conversations/myArtifacts',
    // PA-4：个人工作台聚合读取（身份卡 + 最近任务 + 产物 + 项目历史）
    workbench: '/requirement-conversations/workbench',
    // PA-6：工作台事件推送（SSE，任务状态变化时提示前端重拉聚合）
    workbenchStream: '/requirement-conversations/workbench/stream',
    // PA-11：助理对话（检索增强问答；不产出任务草案）
    assistantCreate: '/requirement-conversations/assistant/create',
    assistantSend: (id: string | number) => `/requirement-conversations/assistant/send/${enc(id)}`,
    // PA-11 SSE 流式：与同步端点同参，事件协议与需求对话一致（含停止生成）
    assistantStreamCreate: '/requirement-conversations/assistant/streamCreate',
    assistantStreamSend: (id: string | number) =>
      `/requirement-conversations/assistant/streamSend/${enc(id)}`,
    assistantStreamRegenerate: (id: string | number) =>
      `/requirement-conversations/assistant/streamRegenerate/${enc(id)}`,
    assistantCreateTaskFromContext: (id: string | number) => `/requirement-conversations/assistant/createTaskFromContextById/${enc(id)}`,
    // PA-18：工作台历史对话检索 / 删除
    assistantSearch: '/requirement-conversations/assistant/search',
    assistantDelete: (id: string | number) => `/requirement-conversations/assistant/deleteById/${enc(id)}`,
    // PA-12：上下文窗口占用 / 手动压缩
    contextWindow: (id: string | number) => `/requirement-conversations/contextWindowById/${enc(id)}`,
    compact: (id: string | number) => `/requirement-conversations/compactById/${enc(id)}`,
    plannerOptions: '/requirement-conversations/listPlannerOptions',
    // 工作台 Composer「选模型」候选：已注册的纯 LLM 模型（无角色），与 listPlannerOptions 是两套候选集
    listLlmModelOptions: '/requirement-conversations/listLlmModelOptions',
    list: '/requirement-conversations',
    detail: (id: string | number) => `/requirement-conversations/getById/${enc(id)}`,
    finalize: (id: string | number) => `/requirement-conversations/finalizeById/${enc(id)}`,
    gitIntent: (id: string | number) => `/requirement-conversations/gitIntentById/${enc(id)}`,
    gitPreflight: (id: string | number) => `/requirement-conversations/gitPreflightById/${enc(id)}`,
    gitIntentDecision: (id: string | number) => `/requirement-conversations/gitIntentDecisionById/${enc(id)}`,
    gitCredentialBind: (id: string | number) => `/requirement-conversations/gitCredentialBindById/${enc(id)}`,
    // GT-14-F2：会话绑定项目工作区（唯一写点）
    bindWorkspace: (id: string | number) => `/requirement-conversations/${enc(id)}/workspace`,
    regenerate: (id: string | number) => `/requirement-conversations/regenerateById/${enc(id)}`,
    abandon: (id: string | number) => `/requirement-conversations/abandonById/${enc(id)}`,
    deleteById: (id: string | number) => `/requirement-conversations/deleteById/${enc(id)}`
  },
  planner: {
    // Planner Chat 输入优化（PromptEnhancer）：当前输入 → 结构化优化版，预览后用户自行回填
    promptEnhance: '/planner/prompt/enhance'
  },
  dashboard: {
    stats: '/dashboard/getStats'
  },
  // 管理端收件箱：/agent/inbox 是「Agent 视角（按 _authId 取自己的）」，
  // admin 没有 _authId ⇒ 恒返回空；管理端改用 /inbox（可看全部、可按 agent 过滤）。
  inbox: {
    list: '/inbox/list',
    unreadCount: '/inbox/getUnreadCount',
    markRead: (id: string | number) => `/inbox/markReadById/${enc(id)}`,
    archive: (id: string | number) => `/inbox/archiveById/${enc(id)}`
  },
  // 人侧站内消息（MSG-5，设计 §3.9）：登录可读，恒按当前用户归属过滤;
  // notification.enabled 开关 OFF 时读取返回空 / 未读 0（停发 + 隐藏）。
  notification: {
    features: '/user-notification/features',
    page: '/user-notification/pageByReceiver',
    unreadCount: '/user-notification/unreadCount',
    markRead: (id: string | number) => `/user-notification/markRead/${enc(id)}`,
    markAllRead: '/user-notification/markAllRead',
    archive: (id: string | number) => `/user-notification/archive/${enc(id)}`,
    archiveAll: '/user-notification/archiveAll',
    stream: '/user-notification/stream'
  },
  // 置顶公告（MSG-6，设计 §3.9）：published/seen/unreadCount 登录可读;
  // manage/draft/publish/archive/history/schemaHistory 走 notice:view / notice:edit 动作码。
  // announcement.enabled 开关 OFF 时 published 返回空、unreadCount=0（停发 + 隐藏）。
  announcement: {
    published: '/announcement/published',
    seen: (id: string | number) => `/announcement/seen/${enc(id)}`,
    unreadCount: '/announcement/unreadCount',
    manage: '/announcement/manage',
    draft: '/announcement/draft',
    publish: '/announcement/publish',
    archive: '/announcement/archive',
    history: '/announcement/history',
    schemaHistory: '/announcement/schemaHistory'
  },
  modules: {
    list: (taskId: string | number) => `/modules/findModulesByTaskId/${enc(taskId)}`,
    set: (taskId: string | number) => `/modules/setModulesByTaskId/${enc(taskId)}`
  },
  reviews: {
    list: '/reviews',
    getById: (id: string | number) => `/reviews/getById/${enc(id)}`,
    create: '/reviews'
  },
  scores: {
    me: '/scores/me',
    leaderboard: '/scores/getLeaderboard',
    logs: '/scores/listLogs',
    adjust: '/scores/adjust'
  },
  rules: {
    list: '/rules',
    getById: (id: string | number) => `/rules/getById/${enc(id)}`,
    create: '/rules',
    update: (id: string | number) => `/rules/updateById/${enc(id)}`,
    delete: (id: string | number) => `/rules/deleteById/${enc(id)}`
  },
  // G-012 RBAC 管理端（Sa-Token 权限体系）：角色 CRUD + 权限绑定 / 用户分页 + 角色分配 / 菜单树
  rbac: {
    roles: '/admin/roles',
    roleById: (id: string | number) => `/admin/roles/${enc(id)}`,
    rolePermissions: (id: string | number) => `/admin/roles/${enc(id)}/permissions`,
    permissions: '/admin/permissions',
    /** 角色授权候选权限（后端已排除 group:* 菜单分组目录） */
    assignablePermissions: '/admin/permissions/assignable',
    // BASE-2.1 菜单/权限管理：全量权限树 + CRUD（MENU 挂层级 + API 平铺）
    permissionTree: '/admin/permissions/tree',
    permissionCreate: '/admin/permissions',
    permissionUpdate: (id: string | number) => `/admin/permissions/${enc(id)}`,
    permissionDelete: (id: string | number) => `/admin/permissions/${enc(id)}`,
    // BASE-3.3 权限数据规则（受控枚举）
    permissionDataRule: (id: string | number) => `/admin/permissions/${enc(id)}/data-rule`,
    userPage: '/admin/users/page',
    /** 新增用户（BASE-4.5，需 user:add） */
    userCreate: '/admin/users',
    userById: (id: string | number) => `/admin/users/${enc(id)}`,
    userRoles: (id: string | number) => `/admin/users/${enc(id)}/roles`,
    userPassword: (id: string | number) => `/admin/users/${enc(id)}/password`,
    // BASE-3.2 部门组织架构
    departs: '/admin/departs',
    departTree: '/admin/departs/tree',
    departById: (id: string | number) => `/admin/departs/${enc(id)}`,
    userDeparts: (id: string | number) => `/admin/users/${enc(id)}/departs`,
    menuTree: '/menus/tree'
  }
}
