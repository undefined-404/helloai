package com.helloai.core.review.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.helloai.common.constant.ReviewResult;
import com.helloai.core.review.dto.DefectDistribution;
import com.helloai.core.review.dto.QualityTrendPoint;
import com.helloai.core.review.dto.RecheckStats;
import com.helloai.core.review.dto.ReviewerLeniency;
import com.helloai.core.review.dto.ReworkRoundPoint;
import com.helloai.core.review.entity.ReviewRecheckLog;
import com.helloai.core.review.entity.ReviewRecord;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 审查服务接口：人工审查、自动核验落库与审查记录查询。
 */
public interface ReviewService extends IService<ReviewRecord> {

    /**
     * 人工审查子任务：校验状态与参数后落库，并按结果驱动子任务流转与评分奖励。
     *
     * @param subTaskId       子任务 ID
     * @param reviewerAgentId 审查 Agent ID
     * @param result          审查结论（APPROVED / REJECTED）
     * @param score           评分 1-5
     * @param issues          驳回时的问题描述（必填）
     * @param comment         审查意见，可空
     * @param reworkAgentId   驳回后的返工 Agent ID，可空
     * @return 已持久化的 ReviewRecord
     */
    ReviewRecord createReview(Long subTaskId, Long reviewerAgentId,
                              ReviewResult result, int score,
                              String issues, String comment, Long reworkAgentId);

    /**
     * 人工通过整条链路（并发安全入口，非事务）：在任务级交付锁内串行执行
     * 复核校验 → 候选准备（含 reviewedSha）→ 审核落库事务（提交）→ git 收口（四值闸门 → FF → 发布 → 交付状态推进）。
     *
     * <p><b>为什么整条链路要进任务锁</b>：校验、候选准备、审核事务、发布分散在多个事务里，
     * 并发/重复提交时后到者可能在先到者提交前通过校验，随后重做候选准备（清空证据）并把
     * 已通过的审核打成 {@code DELIVERY_BLOCKED}。入锁后拿锁复查状态：先到者完成后后到者
     * 看到子任务已非 {@code REVIEW/DEAD_LETTER} 直接拒绝（零副作用）；拿锁超时同样 fail-close。</p>
     */
    ReviewRecord approveManualReview(Long subTaskId, Long reviewerAgentId,
                                     int score, String issues, String comment, Long reworkAgentId);

    /**
     * 人工审查请求的廉价校验（无副作用）：结论白名单、驳回必填 {@code issues}、
     * 评分范围、子任务存在且处于 {@code REVIEW/DEAD_LETTER}。
     *
     * <p>供调用方在候选准备（克隆/合并/验收）之前先做校验，避免非法请求先产生副作用。</p>
     */
    void validateManualReviewRequest(Long subTaskId, ReviewResult result, int score, String issues);

    /**
     * 人工通过前的候选闸门（非事务公开入口，必须在 {@link #createReview} 之前调用）：
     * git 子任务若尚无就绪候选，补做候选集成 + 候选验收，并记录审核对象 reviewedSha。
     * 失败时落 DELIVERY_BLOCKED 并抛 {@link com.helloai.common.base.BizException}
     * （{@code NOTHING_TO_SYNC} 除外：执行方未交代码不记受阻）。
     */
    void prepareCandidateForManualApproval(Long subTaskId);

    /**
     * 人工通过后的 git 边界收口（非事务公开入口，必须在 {@link #createReview} 事务提交之后调用）：
     * 候选四值闸门 → FF → 发布 → 发布事实写回 → 交付状态推进。
     *
     * <p><b>为什么必须移出 {@link #createReview} 事务</b>：收口链路里的
     * {@code promoteLocked} 会在事务内 {@code UPDATE task}（交付状态）持行锁，而
     * {@code GitBoundarySyncService} 写证据/发布事实走 {@code REQUIRES_NEW}
     * （{@code patchContextInNewTx} / {@code updateContextInNewTx}）又要更新同一 task 行，
     * 同线程自己等自己（PG 默认 {@code lock_timeout=0} 会一直挂起）。</p>
     */
    void finalizeApprovedManualReview(Long subTaskId);

    /**
     * 查询指定子任务的全部审查记录，按轮次升序。
     *
     * @param subTaskId 子任务 ID
     * @return 审查记录列表；不存在时返回空列表
     */
    List<ReviewRecord> getBySubTaskId(Long subTaskId);

    /**
     * 自动核验落库（仅记录，不做状态流转、不做奖励加减分）。
     *
     * <p>与 {@link #createReview} 的分工：自动核验链路由 SubTaskReviewService
     * 自己负责 complete/rework，本方法只把判定结果写进 review_record，
     * 使自动核验与人工审查同表可查；{@code remark="AUTO_REVIEW"} 标记来源。</p>
     *
     * @param subTaskId       子任务 ID
     * @param reviewerAgentId 审查 Agent ID
     * @param result          审查结论
     * @param score           评分 1-5
     * @param issues          问题描述，可空
     * @param comment         审查意见，可空
     * @param coverage        验收点覆盖清单（`RV-3`，已归一）；可空 ⇒ 列留 NULL
     * @param snapshot        判定快照（`RV-5`，附件集合 + 产出摘要）；可空 ⇒ 列留 NULL
     * @return 已持久化的 ReviewRecord
     */
    ReviewRecord recordAutoReview(Long subTaskId, Long reviewerAgentId,
                                  ReviewResult result, int score,
                                  String issues, String comment,
                                  List<Map<String, String>> coverage,
                                  Map<String, Object> snapshot);

    /**
     * 抽检候选计数：窗口内可复判的 review_record 数
     * （反馈回路，供 ReviewerRecheckTask 按抽样比例折算批量）。
     *
     * <p>`RV-6`：候选含 APPROVED 与「有快照的 REJECTED」两类。</p>
     *
     * @param since 窗口起点（含）；null 时按全量统计
     */
    long countRecheckCandidates(OffsetDateTime since);

    /**
     * 抽检候选 ID 列表：`RV-6` 驳回优先，同结果类型内按落库时间升序（先审先抽）。
     *
     * @param since 窗口起点（含）；null 时按全量统计
     * @param limit 批量上限
     */
    List<Long> listRecheckCandidateIds(OffsetDateTime since, int limit);

    /**
     * 抽检复审落库（反馈回路）：一条抽检日志 = 一次复审判定。
     *
     * <p>抽检只度量不改状态：子任务已按原判推进，本记录仅供放水率统计
     * 与人工复核追溯（discrepancy=1 表示原 APPROVED 复审 REJECTED）。</p>
     *
     * @param reviewRecordId  被抽检的审查记录 ID
     * @param subTaskId       被抽检子任务 ID
     * @param originalResult  原判结果
     * @param recheckResult   复审判定
     * @param discrepancy     放水标记（true=原 APPROVED 复审 REJECTED）
     * @param reviewerAgentId 执行复审的 Reviewer Agent ID
     * @param score           复审评分（1-5）
     * @param issues          复审驳回时的问题描述，可空
     * @param comment         复审意见，可空
     * @return 已持久化的 ReviewRecheckLog
     */
    ReviewRecheckLog recordRecheck(Long reviewRecordId, Long subTaskId,
                                   ReviewResult originalResult, ReviewResult recheckResult,
                                   boolean discrepancy, Long reviewerAgentId,
                                   Integer score, String issues, String comment);

    /**
     * 抽检偏差统计（`RV-6`）：窗口内按原判结果分组的有效复判数与分歧数。
     *
     * <p>`approved.divergent` = 放水（原通过、复判驳回）；
     * `rejected.divergent` = 误伤（原驳回、复判通过）。跳过不写日志，不进分母。</p>
     *
     * @param since 窗口起点（含）；null 时按全量统计
     */
    RecheckStats recheckStats(OffsetDateTime since);

    /**
     * 质量趋势源（看板）：窗口内按天分组的审查统计。
     *
     * @param days 统计窗口（天）；&lt;=0 按 30 兜底
     * @return 按日期升序的趋势点；窗口内无数据返回空列表
     */
    List<QualityTrendPoint> statsTrendSource(int days);

    /**
     * 驳回原因分布（看板）：窗口内 issues 的 {@code [defect]} 标签计数。
     *
     * <p>解析口径与质量画像增量/rebuild 一致（复用 agent 域 DefectLabelParser）。</p>
     *
     * @param days 统计窗口（天）；&lt;=0 按 30 兜底
     * @return 按计数降序（同计数按标签字典序）；无标签返回空列表
     */
    List<DefectDistribution> statsDefectDistribution(int days);

    /**
     * 返工轮次分布（看板）：窗口内按审查轮次分组计数。
     *
     * @param days 统计窗口（天）；&lt;=0 按 30 兜底
     * @return 按 round 升序；窗口内无数据返回空列表
     */
    List<ReworkRoundPoint> statsReworkDistribution(int days);

    /**
     * Reviewer 放水率（看板）：窗口内审查者维度通过率统计。
     *
     * @param days 统计窗口（天）；&lt;=0 按 30 兜底
     * @return 按审查记录数降序；reviewerName 经 agent 域服务补名（缺失显示 ID 字符串）
     */
    List<ReviewerLeniency> statsReviewerLeniency(int days);
}
