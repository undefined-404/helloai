package com.helloai.core.task.port;

import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.SubTaskStatus;

import java.util.List;

/**
 * Git 交付面板只读聚合视图（`GT-15` / `B4-3`，字段契约对齐前端 {@code types/gitDelivery.ts}）。
 *
 * <p>全部字段由既有事实现场组装（task / workspace / project / 时间线 / JGit 现算），不新增表、
 * 不落 diff 第二事实源；不存在的真值以 {@code null} 表达，不编造占位。</p>
 */
public record TaskGitDeliveryView(
        Long taskId,
        String taskTitle,
        DeliveryState state,
        boolean required,
        Workspace workspace,
        Changes changes,
        Acceptance acceptance,
        String checkoutCommand,
        Actions actions,
        List<String> warnings,
        List<SubTaskSummary> subTasks) {

    public record Workspace(
            String projectName,
            String repoUrl,
            Long projectId,
            Long workspaceId,
            String workspacePath,
            String baseBranch,
            String branch,
            String headSha,
            String headSubject,
            String headAt,
            String leaseOwner,
            Integer queuePosition,
            Integer queueTotal) {
    }

    public record FileChange(
            String path,
            String changeType,
            int additions,
            int deletions,
            boolean binary,
            String diff) {
    }

    public record Commit(
            String sha,
            Long subTaskId,
            String author,
            String subject,
            String at) {
    }

    public record Changes(
            String baseSha,
            String mergedSha,
            int commitCount,
            List<FileChange> files,
            List<Commit> commits) {
    }

    public record Reviewer(
            String verdict,
            String agentName,
            String at,
            String comment) {
    }

    public record Acceptance(
            AcceptanceKind kind,
            String command,
            String status,
            Integer exitCode,
            Long durationMs,
            String environment,
            String executedAt,
            String verifiedSha,
            String publishedSha,
            String consistency,
            String outputSummary,
            Reviewer reviewer) {
    }

    public record Actions(
            boolean canApprove,
            boolean canReject,
            boolean canRerun,
            /** 任务已处于终态（DONE / CANCELLED）：交付面板只读，前端隐藏修改类按钮 */
            boolean taskTerminal,
            String blockedReason) {
    }

    /** FIX-1：任务级面板的子任务交付概览；验收/审查按 subTaskId 聚合，不互相覆盖。 */
    public record SubTaskSummary(
            Long subTaskId,
            String title,
            SubTaskStatus status,
            AcceptanceKind acceptanceKind,
            String acceptanceStatus,
            String reviewerVerdict,
            String verifiedSha,
            String publishedSha) {
    }
}
