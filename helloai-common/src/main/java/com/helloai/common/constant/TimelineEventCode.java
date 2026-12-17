package com.helloai.common.constant;

/**
 * 时间线展示事件码（REF-6.8 服务端单一来源）。
 *
 * <p>承载前端事件时间线（sequenceFlow / eventMeta）渲染所需的 <b>代码 → 人话 label/desc</b>
 * 字典，作为<b>唯一事实源</b>：前端不再保留硬编码副本，经 {@code /api/events/catalog}
 * 拉取（与技能目录 REF-1.2c 同一范式）。</p>
 *
 * <p><b>与 {@link AgentEventType} 的区别</b>：{@link AgentEventType} 是 agent_event 的粗粒度
 * 分类（Run/Turn/Step/Review，16 条）；本类是 task_timeline/对话消息展示用的细粒度事件码</p>
 *
 * <p><b>收录口径</b>：仅收<b>用户可见</b>的展示码（code + label 非空）。内部码（无前端
 * 展示）不在此枚举，另见写点常量。新增展示码 = 在此补一条 + 前端经 catalog 自动可见。</p>
 */
public enum TimelineEventCode {

    AGENT_COMPLETED("agent_completed", "Agent 完成", "执行 Agent 完成本轮处理并提交"),
    AGENT_EXTERNAL_FALLBACK_TRIGGERED("agent_external_fallback_triggered", "外部执行兜底触发", "外部 Agent 无在跑子任务时触发阈值回退兜底（仅写冷却标记）"),
    AGENT_OFFLINE("agent_offline", "Agent 离线", "Agent 判为离线（历史事件；payload 带离线原因与触发上下文）"),
    AGENT_SLEEP("agent_sleep", "Agent 休眠", "Agent 进入休眠，不再接收派单（次日打卡后恢复在岗）"),
    AGENT_STARTED("agent_started", "Agent 开始", "执行 Agent 开始处理子任务"),
    AGENT_WAKE("agent_wake", "Agent 唤醒", "Agent 从休眠被唤醒（转离线，待再次打卡恢复在岗）"),
    ATTACHMENT_DELETED("attachment_deleted", "删除产出", "执行 Agent 删除了此前上传的产出附件（止损即停、零残留）"),
    CONTEXT_BUILT("context_built", "上下文装配", "执行上下文已装配"),
    ENVIRONMENT_RESOLVED("environment_resolved", "环境解析", "已确定执行环境"),
    REQUIREMENT_DESCRIPTION_SECTION_MISSING("requirement_description_section_missing", "需求小节缺失", "澄清会话的需求描述缺少必需小节（会话级事件，payload 带 conversationId）"),
    REVIEW_APPROVED("review_approved", "核验通过", "核验通过，子任务完成"),
    REVIEW_REJECTED("review_rejected", "核验驳回", "核验未通过，需要返工"),
    REVIEW_STARTED("review_started", "核验开始", "系统开始核验产出"),
    REWORK_STARTED("rework_started", "返工开始", "子任务进入返工流程"),
    RUN_COMPLETED("run_completed", "Run 完成", "一次需求完整执行完成"),
    RUN_CREATED("run_created", "Run 创建", "一次需求完整执行启动"),
    SANDBOX_COMMAND_EXECUTED("sandbox_command_executed", "沙箱命令执行", "模型在沙箱内执行了一条命令（payload 含 command 前缀 / exitCode / truncated / digest，SR-5 调用台账）"),
    SANDBOX_COMMAND_TIMED_OUT("sandbox_command_timed_out", "沙箱命令超时", "命令超时（exitCode=124）但工作区保留（SL-7：超时不销毁容器，payload 含 command 前缀 / timeoutSeconds）"),
    SELF_REVIEW_EVIDENCE_CHECKED("self_review_evidence_checked", "自审证据核对", "收尾轮自审证据块与沙箱台账对账（SR-2：missing / malformed / verified / self_reported_mismatch）"),
    SELF_REVIEW_FAILED("self_review_failed", "自审未通过", "收尾轮自审闸门判证据缺失或与台账不符，已按上限重跑仍不合格（SR-3：payload 含档位 / 失败原因 / 重跑次数，状态流转不变，仍由出口分类与 reviewer 决定）"),
    SKILL_RESOLVED("skill_resolved", "技能解析", "已解析执行所需技能"),
    SUB_TASK_ARTIFACT_MATERIALIZED("sub_task_artifact_materialized", "产出物化", "执行产出已物化为附件，可在产出附件中下载"),
    SUB_TASK_AUTO_EXECUTE_DISPATCH("sub_task_auto_execute_dispatch", "自动派单", "系统自动把子任务分派给执行 Agent"),
    SUB_TASK_AUTO_EXECUTE_DISPATCH_ENTER("sub_task_auto_execute_dispatch_enter", "进入派单", "系统进入自动派单流程"),
    SUB_TASK_AUTO_EXECUTE_DISPATCH_FAIL("sub_task_auto_execute_dispatch_fail", "派单失败", "执行命令派发失败，具体原因见事件详情；系统将按超时策略自动重派"),
    SUB_TASK_AUTO_EXECUTE_DISPATCH_OK("sub_task_auto_execute_dispatch_ok", "派单成功", "已成功把子任务交给执行 Agent"),
    SUB_TASK_AUTO_REVIEW_PASSED("sub_task_auto_review_passed", "核验通过", "自动核验通过，子任务达标"),
    SUB_TASK_AUTO_REVIEW_REJECTED("sub_task_auto_review_rejected", "核验驳回", "自动核验未通过，需要返工"),
    SUB_TASK_AUTO_REVIEW_SKIP_MAX_REWORK("sub_task_auto_review_skip_max_rework", "跳过核验", "已达最大返工次数，跳过核验"),
    SUB_TASK_AUTO_REVIEW_SKIP_REPEATED_FAILURE("sub_task_auto_review_skip_repeated_failure", "核验重复失败短路", "自动核验连续失败且判定为结构性失败，短路转死信不再耗轮次"),
    SUB_TASK_AUTO_REVIEW_UNPARSEABLE("sub_task_auto_review_unparseable", "核验异常", "核验结果无法解析"),
    SUB_TASK_AUTO_REVIEW_EXECUTION_FAILED("sub_task_auto_review_execution_failed", "核验调用失败", "核验 LLM 调用异常/超时（与「结果无法解析」区分），子任务停留 REVIEW 等人工"),
    SUB_TASK_AUTO_REVIEW_VERDICT_WARN("sub_task_auto_review_verdict_warn", "核验判定告警", "静态判定校验器记录了判定瑕疵（payload 的 findings[].severity：WARN 只观测、不改判定；BLOCK 会被拦截，按 RV-2 落 INCONCLUSIVE 转人工）"),
    SUB_TASK_AUTO_REVIEW_INCONCLUSIVE("sub_task_auto_review_inconclusive", "核验不可判定", "自动核验结论不可采信（判定矛盾 / 证据不可得 / 视觉证据不可得，原因见事件详情与人工介入面板），落 INCONCLUSIVE 并停 REVIEW 转人工（RV-2：不消耗返工预算）"),
    SUB_TASK_CLAIM_REJECTED("sub_task_claim_rejected", "认领被拒", "该 Agent 不在任务执行者白名单内或缺少必需技能，认领未通过"),
    SUB_TASK_CODE_COMMITTED("sub_task_code_committed", "代码提交", "执行产出已提交到该子任务的执行者分支（payload 含 outcome / branch / sha；outcome=FAILED 时 reason 说明原因，且不重试）"),
    GIT_BOUNDARY_SYNCED("git_boundary_synced", "分支已合并并发布", "子任务审核通过后，执行者分支已合并进任务分支并发布到远端（payload 含 sourceBranch / taskBranch / mergedSha / mergeStatus / publishStatus；GT-8 + GT-12B 同一闸门两个出口）"),
    GIT_ACCEPTANCE_VERIFIED("git_acceptance_verified", "合并后验收已执行", "合并成功后、发布前执行结构化验收命令（GT-8）。payload 含 status（PASSED / FAILED / ENVIRONMENT_UNAVAILABLE / NOT_APPLICABLE / NOT_DECLARED）/ cmd / exitCode / mergedSha。★status=NOT_APPLICABLE 表示文档类子任务未声明验收命令（放行），NOT_DECLARED 表示代码类子任务未声明（拦发布，GT-13 D4），两者都不是通过；ENVIRONMENT_UNAVAILABLE 是平台侧问题（沙箱未启用 / 规格不存在 / cwd 不在 / 超时），命令可能一次都没真正跑起来"),
    GIT_WORKSPACE_ADVANCE_FAILED("git_workspace_advance_failed", "工作区前进失败", "核验前把平台工作区前进到远端任务分支未成功（payload 含 reason / outcome）；此时 reviewer 基于的可能是旧基线，结论里「没看到改动」不等于「没做」"),
    GIT_REMOTE_BRANCH_PREPARED("git_remote_branch_prepared", "远端任务分支已建立", "confirmPlan 后由异步 job 在远端建好 helloai/t{taskId}（payload 含 branch / sha / status；纯外部 agent 任务必须先有它，否则它会自建一条分叉分支且两边都报成功）"),
    GIT_REMOTE_BRANCH_PREPARE_FAILED("git_remote_branch_prepare_failed", "远端任务分支建立失败", "异步建分支 job 未成功（payload 含 status / reason / failures）；连续达到阈值后外部执行者派发会被阻塞并带此原因，故 reason 必须可读"),
    GIT_EXECUTOR_BRANCH_CLEANED("git_executor_branch_cleaned", "执行者分支已清理", "子任务已合入任务分支后，远端执行者分支已删除（payload 含 sourceBranch / sourceSha / taskBranch / publishedSha / deleteStatus；任务分支与 git_boundary_synced 时间线继续保留审计证据）"),
    GIT_EXECUTOR_BRANCH_ARCHIVED("git_executor_branch_archived", "执行者分支已归档并清理", "未合入/被打回的执行者分支先打归档 tag 再删除远端分支（payload 含 sourceBranch / sourceSha / archiveTag / deleteStatus；归档失败时不删分支）"),
    GIT_EXECUTOR_BRANCH_CLEANUP_FAILED("git_executor_branch_cleanup_failed", "执行者分支清理失败", "执行者分支清理/归档失败且保留远端分支（payload 含 branch / scope / stage / reason；失败不伪装成清理成功，任务终态兜底会继续重试）"),
    GIT_CREDENTIAL_ISSUED("git_credential_issued", "Git 凭证已签发", "外部 CLI Agent 通过平台换取 Git 凭证（GT-7③）。payload 含 agentId / subTaskId / repoUrl / branchName / expiresAt；不含令牌与用户名，令牌不落库。TTL 是平台授权的展示时窗，不是远端令牌的吊销时间"),
    SUB_TASK_CONTRACT_BACKFILLED("sub_task_contract_backfilled", "契约内容回填", "完成时回填子任务契约内容（原 content 为空，从产出补齐）"),
    SUB_TASK_DEAD_LETTER("sub_task_dead_letter", "进入死信", "多次失败，子任务进入死信池"),
    SUB_TASK_DEAD_LETTER_MANUAL_ASSIGN("sub_task_dead_letter_manual_assign", "死信重派", "人工把死信子任务重新指派给 Agent"),
    SUB_TASK_DERIVED_COMPLETED("sub_task_derived_completed", "派生任务完成", "派生 Task 已完成，原子任务按完成态传播自动置为完成（ADR-008 §5）"),
    SUB_TASK_DERIVED_FAILED("sub_task_derived_failed", "派生任务未产出", "派生 Task 以取消或无产出结束，原子任务转入重构待人工（ADR-008 §13.4）"),
    SUB_TASK_DEPS_CONTEXT_LOADED("sub_task_deps_context_loaded", "参考上游产出", "执行 Agent 已读取前置子任务的交付结果，作为本次执行的参考"),
    SUB_TASK_DISPATCH_DEFERRED("sub_task_dispatch_deferred", "派发推迟", "下游节点分发失败，保持 PENDING 等待兜底重派"),
    SUB_TASK_DISPATCH_FALLBACK("sub_task_dispatch_fallback", "熔断降级换人", "原执行 Agent 不可用（熔断 / 离线），系统已把该子任务改派给替代 Agent 执行"),
    SUB_TASK_DISPATCH_NO_ALTERNATIVE("sub_task_dispatch_no_alternative", "无可用替代执行者", "原执行 Agent 不可用且当前无满足任务约束的候选执行者，改派未发生，需稍后重试或人工介入"),
    SUB_TASK_DISPATCH_PREPARE("sub_task_dispatch_prepare", "准备分发", "系统开始为该子任务寻找合适的执行 Agent"),
    SUB_TASK_DISPATCH_SKIP_DEPENDENCY("sub_task_dispatch_skip_dependency", "跳过派发（依赖未就绪）", "前置依赖未就绪，本轮不派发"),
    SUB_TASK_DISPATCH_SKIP_NO_CAPABILITY("sub_task_dispatch_skip_no_capability", "跳过派发（无本机能力）", "候选 Agent 无本机执行能力，不派发"),
    SUB_TASK_DUAL_REVIEW_CONSENTED("sub_task_dual_review_consented", "双审共识", "两位评审结论一致，按共识策略落地"),
    SUB_TASK_DUAL_REVIEW_DEGRADED("sub_task_dual_review_degraded", "双审降级", "双审候选不足，降级为单审"),
    SUB_TASK_DUAL_REVIEW_INCOMPLETE("sub_task_dual_review_incomplete", "双审缺失", "双审核验不完整，子任务停留 REVIEW 等人工"),
    SUB_TASK_EXECUTE("sub_task_execute", "执行产出", "执行 Agent 产出了内容"),
    SUB_TASK_EXECUTE_BLOCKED("sub_task_execute_blocked", "执行阻塞", "执行 Agent 自报阻塞，需人工介入（LOG-20261112 新增，为自报阻塞路径补对话结论，避免执行轮悬空）"),
    SUB_TASK_EXECUTE_BEFORE_PLATFORM("sub_task_execute_before_platform", "执行前准备", "执行前的平台准备工作"),
    SUB_TASK_EXECUTE_ENTER("sub_task_execute_enter", "开始执行", "执行 Agent 开始处理子任务"),
    SUB_TASK_EXECUTE_FAILED("sub_task_execute_failed", "执行失败", "子任务执行失败"),
    SUB_TASK_EXECUTE_RESULT_DISCARDED("sub_task_execute_result_discarded", "结果丢弃", "本次执行结果被丢弃（可能已过期）"),
    SUB_TASK_EXECUTE_START("sub_task_execute_start", "开始执行", "执行 Agent 开始处理子任务"),
    SUB_TASK_EXECUTE_SUBMIT("sub_task_execute_submit", "提交产出", "执行 Agent 提交了本次产出"),
    SUB_TASK_EXECUTE_SUCCESS("sub_task_execute_success", "执行成功", "子任务执行成功"),
    DELIVERY_GATE_MISS("delivery_gate_miss", "交付物缺失登记", "成功提交但无产物证据（warn-only，不阻断）"),
    SENSITIVE_CONTENT_DETECTED("sensitive_content_detected", "敏感内容命中", "扫描到疑似敏感内容（log-only，不阻断；payload 含挂点 / 规则 / 偏移 / 指纹，不含原文）"),
    SUB_TASK_EXECUTE_THINKING("sub_task_execute_thinking", "思考过程", "执行 Agent 的思考 / 推理过程"),
    SUB_TASK_EXECUTION_COMMAND_CONSUME("sub_task_execution_command_consume", "领取指令", "执行 Agent 已领取指令，准备开始"),
    SUB_TASK_EXECUTION_COMMAND_CONSUME_SKIPPED("sub_task_execution_command_consume_skipped", "跳过指令", "该执行指令被跳过（可能已被处理）"),
    SUB_TASK_EXECUTION_COMMAND_CREATED("sub_task_execution_command_created", "生成执行指令", "系统已生成执行指令，等待 Agent 领取"),
    SUB_TASK_EXECUTION_COMMAND_POLL_RECOVERY("sub_task_execution_command_poll_recovery", "指令恢复", "系统巡检恢复了一条遗漏的执行指令"),
    SUB_TASK_EXECUTION_TIMEOUT_REASSIGN("sub_task_execution_timeout_reassign", "执行超时改派", "执行超过时限，系统判定超时并转入失败回退链重新分发"),
    SUB_TASK_EXECUTOR_DONE_ISSUES("sub_task_executor_done_issues", "执行完成问题回填", "执行者完成时上报的问题回填到子任务（payload.state 区分成功 / 跳过 / 失败）"),
    SUB_TASK_FALLBACK_SKIP_NEED_HUMAN("sub_task_fallback_skip_need_human", "放弃降级（需人工）", "熔断降级的替代 Agent 也无本机执行能力，标记人工介入"),
    SUB_TASK_FALLBACK_SKIP_POLICY("sub_task_fallback_skip_policy", "放弃降级（策略）", "按任务约束策略不执行熔断降级"),
    SUB_TASK_LEASE_RECLAIMED("sub_task_lease_reclaimed", "租约回收", "在飞租约过期被回收（仅审计用途，不阻断回收主链路）"),
    SUB_TASK_LLM_CALL_END("sub_task_llm_call_end", "大模型返回", "大模型已返回生成结果"),
    SUB_TASK_LLM_CALL_FAILED("sub_task_llm_call_failed", "大模型失败", "调用大模型失败（超时或网络异常）"),
    SUB_TASK_LLM_CALL_START("sub_task_llm_call_start", "调用大模型", "执行 Agent 开始请求大模型生成内容"),
    SUB_TASK_MANUAL_INTERVENTION_REQUIRED("sub_task_manual_intervention_required", "人工介入", "系统判定该子任务需要人工处置（改派/人工通过/人工驳回）"),
    SUB_TASK_MANUAL_INTERVENTION_CLEARED("sub_task_manual_intervention_cleared", "人工介入已解除", "人工拍板（重新调度 / 换人）后清除人工介入标记，自动链恢复可重派（与上方 REQUIRED 成对）"),
    SUB_TASK_MANUAL_REVIEW_PASSED("sub_task_manual_review_passed", "人工验收通过", "管理员人工审定通过，子任务完成（LOG-20260903-005 新增，与自动核验对称）"),
    SUB_TASK_MANUAL_REVIEW_REJECTED("sub_task_manual_review_rejected", "人工驳回", "管理员人工驳回返工/改派（LOG-20260903-005 新增，与自动核验对称）"),
    SUB_TASK_MANUAL_REWORK_RESET("sub_task_manual_rework_reset", "人工改派", "人工驳回并改派执行者，同时重置返工计数"),
    SUB_TASK_NO_CANDIDATE("sub_task_no_candidate", "暂无可用执行者", "当前没有空闲或可用的候选执行 Agent，系统将自动重试派发"),
    SUB_TASK_OFFLINE_REASSIGN("sub_task_offline_reassign", "离线改派", "分配后 Agent 心跳丢失（离线），系统自动改派其他 Agent"),
    SUB_TASK_RECHECK_CONSISTENT("sub_task_recheck_consistent", "抽检一致", "抽检复审与原判定一致"),
    SUB_TASK_RECHECK_DISCREPANCY("sub_task_recheck_discrepancy", "抽检分歧", "抽检复审与原判定不一致，仅度量不改状态"),
    SUB_TASK_RECHECK_SKIPPED("sub_task_recheck_skipped", "抽检跳过", "抽检复审未执行（无独立 Reviewer 或复审不可判定），本轮跳过（RV-4 可观测）"),
    SUB_TASK_REDISPATCH_SKIPPED("sub_task_redispatch_skipped", "跳过重派", "闸门判定不满足重派条件，本轮跳过（不空烧重派预算）"),
    SUB_TASK_REPORT_BLOCKED("sub_task_report_blocked", "执行受阻", "子任务被标记为阻塞，需要人工介入"),
    SUB_TASK_REPORT_BLOCKED_SKIPPED("sub_task_report_blocked_skipped", "跳过阻塞上报", "重复或无效的阻塞上报被忽略"),
    SUB_TASK_REVIEW_DEAD_LETTER("sub_task_review_dead_letter", "核验熔断", "核验返工超过上限，子任务进入死信池，等待人工决定通过/改派"),
    SUB_TASK_REVIEW_SKIP_NO_CAPABILITY("sub_task_review_skip_no_capability", "核验跳过（无本机能力）", "执行密集任务由无本机能力 Agent 提交，自动核验跳过（★2026-10-25 起核验侧不再产生：能力闸降为只观测，由证据闸接管；常量保留仅用于历史数据渲染）"),
    SUB_TASK_REVIEW_SKIP_NO_EVIDENCE("sub_task_review_skip_no_evidence", "核验跳过（无证据）", "无产出证据支撑，自动核验跳过"),
    SUB_TASK_REVIEWER_DISAGREEMENT("sub_task_reviewer_disagreement", "双审分歧", "两位评审结论不一致，转人工介入"),
    SUB_TASK_REVIEW_SCORE_INCONSISTENT("sub_task_review_score_inconsistent", "核验结论矛盾", "核验给出 pass=true 但 score 低于及格线，结论自相矛盾，转人工介入（MED-2）"),
    SUB_TASK_SESSION_INTERRUPTED("sub_task_session_interrupted", "会话中断", "执行会话被中断（payload 保留上下文摘要）"),
    SUB_TASK_SPEC_CONTEXT_LOADED("sub_task_spec_context_loaded", "装配任务上下文", "执行 Agent 已装配任务全局上下文与直接前置产出，作为本次执行的参考"),
    SUB_TASK_UNCLAIMED_TIMEOUT_REASSIGN("sub_task_unclaimed_timeout_reassign", "超时未领取改派", "分配后 Agent 超时未领取，系统自动改派其他 Agent"),
    SUBTASK_DUAL_REVIEW_PROMPT("subtask_dual_review_prompt", "双审请求", "双审发起对产出的核验"),
    SUBTASK_DUAL_REVIEW_RESULT("subtask_dual_review_result", "双审共识", "双审按共识策略落定的结论"),
    SUBTASK_DUAL_REVIEW_THINKING("subtask_dual_review_thinking", "双审思考", "双审的分析过程"),
    SUBTASK_DUAL_REVIEW_VERDICT("subtask_dual_review_verdict", "双审结论", "双审给出的核验结论"),
    SUBTASK_RECHECK_PROMPT("subtask_recheck_prompt", "抽检请求", "抽检复审发起的核验"),
    SUBTASK_RECHECK_RESULT("subtask_recheck_result", "抽检结论", "抽检复审结论（只度量不改状态）"),
    SUBTASK_RECHECK_THINKING("subtask_recheck_thinking", "抽检思考", "抽检复审的分析过程"),
    SUBTASK_RECHECK_VERDICT("subtask_recheck_verdict", "抽检审查", "抽检复审给出的核验结论"),
    SUBTASK_REVIEW_PROMPT("subtask_review_prompt", "核验请求", "发起对产出的核验"),
    SUBTASK_REVIEW_INCONCLUSIVE("subtask_review_inconclusive", "核验不可判定", "核验判定不可判定（INCONCLUSIVE），子任务停留 REVIEW 等人工裁决（RV-2）"),
    SUBTASK_REVIEW_SKIP_DISAGREEMENT("subtask_review_skip_disagreement", "跳过核验·双审分歧", "双审结论不一致，停留 REVIEW 等人工裁决"),
    SUBTASK_REVIEW_SKIP_MAX_REWORK("subtask_review_skip_max_rework", "跳过核验·返工超限", "返工次数达上限，跳过自动核验并转入死信等待人工"),
    SUBTASK_REVIEW_SKIP_NO_CAPABILITY("subtask_review_skip_no_capability", "跳过核验·无本机能力", "执行密集任务由无本机执行能力的 Agent 提交，跳过自动核验转人工（★2026-10-25 起核验侧不再产生，常量保留仅用于历史对话流渲染）"),
    SUBTASK_REVIEW_SKIP_NO_EVIDENCE("subtask_review_skip_no_evidence", "跳过核验·无产出证据", "无产出本体（正文与附件皆空），跳过自动核验转人工"),
    SUBTASK_REVIEW_SKIP_REPEATED_FAILURE("subtask_review_skip_repeated_failure", "跳过核验·重复失败", "判定为结构化重复失败，熔断转死信等人工"),
    SUBTASK_REVIEW_THINKING("subtask_review_thinking", "核验思考", "核验的分析过程"),
    SUBTASK_REVIEW_VERDICT("subtask_review_verdict", "核验结论", "核验给出的结论"),
    TASK_ARCHETYPE_FALLBACK("task_archetype_fallback", "交付物原型回落", "终稿未给 / 给了非法 archetype，按 BUILD 回落（B3：回落本身允许，但必须可见——否则「判不出」与「判成 BUILD」无法区分）"),
    TASK_ASSIGNED("task_assigned", "任务分配", "子任务已分配给执行 Agent"),
    TASK_AUTO_COMPLETED("task_auto_completed", "任务完成", "所有子任务完成，主任务自动收尾"),
    TASK_CREATED("task_created", "任务创建", "主任务已创建"),
    TASK_CREATED_FROM_CLARIFY("task_created_from_clarify", "澄清完成建单", "澄清会话定稿后创建任务"),
    TASK_FINAL_REPORT_FAILED("task_final_report_failed", "报告失败", "整合报告生成失败（分章降级后仍失败）"),
    TASK_FINAL_REPORT_GENERATED("task_final_report_generated", "报告已生成", "整合报告生成完成并写回"),
    TASK_FINAL_REPORT_LLM_CALL_START("task_final_report_llm_call_start", "报告调用大模型", "开始调用大模型生成报告章节"),
    TASK_FINAL_REPORT_MAX_REVIEW_REACHED("task_final_report_max_review_reached", "报告审查达上限", "报告审查轮次达上限，停止再审"),
    TASK_FINAL_REPORT_OUTLINE_FAILED("task_final_report_outline_failed", "报告大纲失败", "报告大纲生成或解析失败"),
    TASK_FINAL_REPORT_OUTLINE_ORDER_SUSPECT("task_final_report_outline_order_suspect", "报告大纲顺序可疑", "大纲章节顺序异常，疑似顺序错乱"),
    TASK_FINAL_REPORT_OUTLINE_READY("task_final_report_outline_ready", "报告大纲就绪", "大纲生成完成，进入分章写作"),
    TASK_FINAL_REPORT_REVIEW_DISCARDED_STALE("task_final_report_review_discarded_stale", "报告审查丢弃（陈旧）", "审查前发现已被重新生成 / 回滚接管，旧链审查丢弃"),
    TASK_FINAL_REPORT_REVIEW_FAILED("task_final_report_review_failed", "报告审查失败", "报告审查调用失败"),
    TASK_FINAL_REPORT_REVIEW_ORPHAN_CONVERGED("task_final_report_review_orphan_converged", "报告审查孤儿收敛", "孤儿巡检把长时间停留审查中的报告收敛为完成"),
    TASK_FINAL_REPORT_REVIEW_PASSED("task_final_report_review_passed", "报告审查通过", "报告审查通过"),
    TASK_FINAL_REPORT_REVIEW_REJECTED("task_final_report_review_rejected", "报告审查驳回", "报告审查驳回，需返工"),
    TASK_FINAL_REPORT_REVIEW_SKIPPED("task_final_report_review_skipped", "报告审查跳过", "报告审查跳过并收敛为完成（记录原因）"),
    TASK_LIFECYCLE_RECONCILED("task_lifecycle_reconciled", "生命周期对账修正", "定时对账发现悬挂并重放：任务收尾 / 派生完成传播 / 补齐整合报告（ADR-008 §5，payload 带 check 名）"),
    TASK_FINAL_REPORT_REVIEW_UNPARSEABLE("task_final_report_review_unparseable", "报告审查不可解析", "审查结论无法解析，按证据不足处理"),
    TASK_FINAL_REPORT_REVIEW_WARNED("task_final_report_review_warned", "报告审查告警", "机械软违规（跨章逐字重复 / 覆盖追溯表缺失），交审查重点关注"),
    TASK_FINAL_REPORT_REWORK_DISCARDED_STALE("task_final_report_rework_discarded_stale", "报告返工丢弃（陈旧）", "返工基于旧链已无意义，丢弃不重写不收敛"),
    TASK_FINAL_REPORT_ROLLED_BACK("task_final_report_rolled_back", "报告已回滚", "报告回滚到上一版（当前版 ↔ 上一版互换）"),
    TASK_ITERATION_BACKFILL_FAILED("task_iteration_backfill_failed", "轮次回填失败", "任务轮次回填失败（不影响报告生成）"),
    TASK_PLAN_ASYNC_SUBMITTED("task_plan_async_submitted", "拆解已异步提交", "拆解已提交异步执行，HTTP 线程返回，进度查草案"),
    TASK_PLAN_CHANGE_PLAN_GENERATED("task_plan_change_plan_generated", "生成方案", "已生成 ChangePlan 方案层（版本 / 需求来源 / 证据状态 / 未决项数）"),
    TASK_PLAN_ACCEPTANCE_KIND_MISMATCH("task_plan_acceptance_kind_mismatch", "验收判据错配（放行）", "草案 acceptance 文本写法与声明的 acceptanceKind 疑似错配（TD-5 首期 WARN 放行，记审计不阻断）"),
    TASK_PLAN_ACCEPTANCE_PRECONDITION_UNMET("task_plan_acceptance_precondition_unmet", "验收前置未满足", "验收要求取回外部实证，但对应事实仍为待确认缺口（TD-11 只标注不阻断；核验侧是否豁免见 TD-12）"),
    TASK_PLAN_ACCEPTANCE_PRECONDITION_UNRESOLVABLE("task_plan_acceptance_precondition_unresolvable", "验收前置引用不可解析", "标注引用在本草案 uncertainties 内定位不到，按 fail-safe 不落标注（回落为无豁免）"),
    TASK_PLAN_CONFIRMED("task_plan_confirmed", "确认拆解", "拆解草案已确认"),
    TASK_PLAN_DECISION_RESOLVED("task_plan_decision_resolved", "方案未决项已拍板", "用户/证据回答了高影响未决项，已写回任务规划输入并重新自检（payload 含 requirementRef / mode / answer）"),
    TASK_PLAN_CANCELLED_DRAFT_RETAINED("task_plan_cancelled_draft_retained", "保留已执行的取消草案", "重新拆解前清理旧草案时，部分 CANCELLED 行有执行痕迹被保留（删除会留下孤儿引用）"),
    TASK_PLAN_CONSTRAINTS_MISSING("task_plan_constraints_missing", "拆解约束缺失", "COARSE 粒度子项缺 constraints（记审计，不阻断落库）"),
    TASK_PLAN_APPROACH_UNSELECTED("task_plan_approach_unselected", "方案未选定", "需求包含候选方案但 selectedApproach 缺失/未命中（记审计；拆解侧按 UNCONFIRMED 处理）"),
    TASK_PLAN_DRAFT_FIELD_MISSING("task_plan_draft_field_missing", "拆解草案缺字段", "草案子项缺必需字段（审计先于抛出，可回溯字段与原始输出）"),
    TASK_PLAN_DRAFT_DERIVED("task_plan_draft_derived", "草案已派生", "单条草案派生为独立任务 Y 并触发 Y 的拆解（ADR-008 §5，payload 带 derivedTaskId）"),
    TASK_PLAN_DRAFT_REMOVED("task_plan_draft_removed", "草案已删除", "人工从草案评审删除单条草案（SP-16，非整批作废；payload 带 code/title/remainingDrafts）"),
    TASK_PLAN_DRAFT_REGENERATED("task_plan_draft_regenerated", "草案已重生成", "单条草案已同粒度重生成四要素（TD-9，title/id/dependsOn 不变量）"),
    TASK_PLAN_FAILED("task_plan_failed", "拆解失败", "任务拆解失败"),
    TASK_PLAN_CONTRACT_SLOT_NORMALIZED("task_plan_contract_slot_normalized", "契约位归一", "模型声明了多条契约定义草案，按拓扑序保留一条、其余降级（任务契约是单值资源）"),
    TASK_PLAN_GATE_BLOCKED("task_plan_gate_blocked", "草案门禁阻断", "有阻断项：草案照常落库并带 findings，不可确认（findings 落 sub_task.context.gateFindings）"),
    TASK_PLAN_GATE_WARNED("task_plan_gate_warned", "草案门禁告警", "有告警项，不阻断也不影响确认（如 acceptanceKind 未声明但写法可判定的 WARN）"),
    TASK_PLAN_GENERATED("task_plan_generated", "生成拆解", "已生成任务拆解草案"),
    TASK_PLAN_INLINE_CONSTRAINT_STRIPPED("task_plan_inline_constraint_stripped", "平台约束已剥离", "拆解结果复制了平台级内联约束，已确定性剥离（payload 含草案序号与剥离条数）"),
    TASK_PLAN_LLM_CALL_END("task_plan_llm_call_end", "拆解大模型返回", "拆解调用大模型结束（payload 含耗时与 token 用量）"),
    TASK_PLAN_LLM_CALL_START("task_plan_llm_call_start", "拆解调模型", "开始请求大模型进行任务拆解"),
    TASK_PLAN_REJECTED("task_plan_rejected", "驳回拆解", "拆解草案被驳回"),
    TASK_PLAN_SKILL_FILTERED("task_plan_skill_filtered", "拆解技能被过滤", "草案中的技能不在已知目录，过滤后不落库"),
    TASK_PLAN_SKILL_UNMATCHED("task_plan_skill_unmatched", "拆解技能无承接者", "草案声明的技能当前无任何在岗 Agent 具备，将静默等待派发（不再不可见）；请补充具备该技能的 Agent 或调整指派"),
    TASK_PLAN_TIMEOUT_RECOVERED("task_plan_timeout_recovered", "拆解超时恢复", "拆解超时由定时任务恢复（重置为可重试）"),
    TASK_PLAN_UNCERTAINTY_BLOCKED_BY_NORMALIZED("task_plan_uncertainty_blocked_by_normalized", "缺口影响面已归一", "缺口申报的 blockedBy 含越界 / 自引用 / 重复序号，已丢弃非法项（不阻断落库，TD-13 S2）"),
    TASK_PLAN_UNCERTAINTY_DEGRADED("task_plan_uncertainty_degraded", "不确定性降级", "不确定性条目的类型不在白名单内，降级处理"),
    TASK_PLAN_UNCERTAINTY_MISSING("task_plan_uncertainty_missing", "不确定性缺失", "草案未申报待确认的不确定性（提示可能漏报）"),
    TASK_PLAN_UNCERTAINTY_RELEASED("task_plan_uncertainty_released", "不确定性按假设放行", "确认前人工把 LOW 代价的 UNCONFIRMED 缺口降级为 ASSUMPTION（SP-9；payload 含原 kind/ref/note/impact、操作人、时间、放行理由）"),
    TASK_WORKSPACE_QUEUED("task_workspace_queued", "排队等待工作区", "草案已确认，但同工作区串行租约被占用，任务进入 QUEUED（GT-14-C；payload 含 workspaceId / trigger）"),
    TASK_WORKSPACE_RESUMED("task_workspace_resumed", "排队任务已接续", "工作区租约释放后排队任务接续执行（GT-14-C；payload 含 workspaceId / trigger）"),
    TASK_WORKSPACE_LEASE_RELEASED("task_workspace_lease_released", "工作区租约已释放", "任务终态补偿释放或人工强制释放工作区租约（GT-14-C；payload 含 workspaceId / reason）"),
    TOOL_CALL_COMPLETED("tool_call_completed", "工具返回", "工具调用已返回结果"),
    TOOL_CALL_STARTED("tool_call_started", "工具调用", "Agent 开始调用工具"),
    TOOL_RESOLVED("tool_resolved", "工具解析", "已解析启用的工具清单"),
    REWORK_LIMIT("rework_limit", "核验返工达上限"),
    REVIEW_SKIP_EXECUTION_DENSE_NO_CAPABILITY("review_skip_execution_dense_no_capability", "提交者无本机执行能力"),
    REVIEW_SKIP_NO_EVIDENCE("review_skip_no_evidence", "交付物无物化证据"),
    FALLBACK_SKIP_POLICY("fallback_skip_policy", "任务级策略禁止自动回退"),
    FALLBACK_SKIP_POLICY_RESTRICTED("fallback_skip_policy_restricted", "回退目标不在白名单"),
    FALLBACK_SKIP_EXECUTION_DENSE("fallback_skip_execution_dense", "执行密集不可回退无能力Agent"),
    DISPATCH_SKIP_EXECUTION_DENSE("dispatch_skip_execution_dense", "执行密集不可分配无能力Agent"),
    TASK_DELIVERY_STATE_CHANGED("task_delivery_state_changed", "交付状态变更", "任务交付状态轴（GT-15）发生迁移，payload 固定为 {from, to, reason}"),
    ;

    private final String code;
    private final String label;
    private final String desc;

    TimelineEventCode(String code, String label) {
        this(code, label, "");
    }

    TimelineEventCode(String code, String label, String desc) {
        this.code = code;
        this.label = label;
        this.desc = desc == null ? "" : desc;
    }

    /** 数据库存储值（snake_case）。 */
    public String code() { return code; }

    /** 人话短标签（非空 = 用户可见，可下发目录）。 */
    public String label() { return label; }

    /** 详细说明（可空）。 */
    public String desc() { return desc; }

    /** 反向查：code → 枚举；未知返回 null。 */
    public static TimelineEventCode of(String code) {
        if (code == null) { return null; }
        for (TimelineEventCode c : values()) {
            if (c.code.equals(code)) { return c; }
        }
        return null;
    }
}
