package com.helloai.core.task.port;

import java.util.List;
import java.util.Collection;
import java.util.Map;

/**
 * 审查数据访问端口（§6.146 端口反转）：task 域消费方不依赖 review 域
 * service/entity，一切审查数据诉求经本端口收口（布尔判定/评分事实/摘要/
 * 统计/级联删除），由 review 域 {@code ReviewPortAdapter} 独立实现
 * （review → task 属于合法向下依赖；独立实现而非挂在业务服务上，
 * 避免与 task 域构成构造器依赖环）。
 *
 * <p>返回值只暴露基本类型与 task 域值对象（{@link ReviewFact} /
 * {@link ReviewSummary}），不泄漏 review 域实体，保证 task → review
 * 依赖方向零反向。</p>
 */
public interface ReviewPort {

    /** 最新一条审查记录是否 APPROVED；无审查记录返回 null（用方保持默认值）。 */
    Boolean isLatestReviewApproved(Long subTaskId);

    /** 子任务全部审查事实（按 round 升序）；无记录返回空列表。 */
    List<ReviewFact> listReviewFactsBySubTaskId(Long subTaskId);

    /** 最新一轮审查摘要（结论/评分/评语）；无记录返回 null。 */
    ReviewSummary latestReviewSummary(Long subTaskId);

    /** FIX-1：指定子任务最新一条审查记录（含 reviewer/结论/时间）；无记录返回 null。 */
    LatestReview latestReviewBySubTaskId(Long subTaskId);

    /** 批量取子任务最新一轮审查摘要（按 subTaskId 索引）；无记录的子任务不出现。 */
    Map<Long, ReviewSummary> latestReviewSummaries(Collection<Long> subTaskIds);

    /** 任务下最新一条审查记录（跨全部子任务，按创建时间倒序）；无记录返回 null。 */
    LatestReview latestReviewByTaskId(Long taskId);

    /** 按审查者统计审查记录数。 */
    long countByReviewerAgentId(Long reviewerAgentId);

    /** 按任务统计审查记录数。 */
    long countByTaskId(Long taskId);

    /** 物理删除任务下全部审查记录（任务级联删除使用，用方事务内执行）。 */
    int physicalDeleteByTaskId(Long taskId);
}
