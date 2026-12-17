package com.helloai.core.task.support;

import com.helloai.core.agent.runtime.git.GitExecutorBranchCleanupService;
import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.service.TaskGitDeliveryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 给最终报告生成/审查注入的 {@code FINAL_DELIVERY_FACTS}：由平台服务端确定性拼装。
 *
 * <p>为什么不让 LLM 自己从任务过程总结：旧子任务产出是执行当时的文本，可能落后于最终代码
 * （例如后续纠偏/复审改口）。报告必须以最终 Git 交付视图为最高优先级事实源；否则会把
 * 已废弃的旧结论写成当前事实，也会把已清理的临时执行者分支误写成交付目标。</p>
 *
 * <p>用 {@link ObjectProvider} 延迟取 {@code TaskGitDeliveryService}：该服务依赖
 * {@code TaskLifecycleService}，而生命周期又依赖 {@code TaskFinalReportService}；
 * 若这里直接注入会在启动期形成循环。报告只在任务收尾后的后台线程被调用，届时取 bean 安全。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FinalReportDeliveryFactsService {

    private static final int MAX_FILES = 80;
    private static final int MAX_COMMITS = 40;
    private static final int MAX_SUBTASKS = 40;

    private final ObjectProvider<TaskGitDeliveryService> taskGitDeliveryServiceProvider;

    /**
     * 读取任务交付视图并渲染最终事实快照。
     *
     * @param taskId      任务 ID
     * @param taskContext 任务 context（读取清理状态等补充事实）
     */
    public String build(Long taskId, Map<String, Object> taskContext) {
        if (taskId == null) {
            return "### 最终交付事实快照\n（任务 ID 为空，无交付事实快照）\n";
        }
        try {
            TaskGitDeliveryService service = taskGitDeliveryServiceProvider.getIfAvailable();
            if (service == null) {
                return "### 最终交付事实快照\n（交付读模型服务不可用，报告不得自行推断最终交付分支/提交状态）\n";
            }
            TaskGitDeliveryView view = service.getForInternal(taskId);
            return render(view, taskContext);
        } catch (Exception e) {
            log.warn("组装最终报告交付事实快照失败（fail-open 为显式不可用说明，不伪造事实）: taskId={}, err={}",
                    taskId, e.getMessage());
            return "### 最终交付事实快照\n（读取失败：" + safe(e.getMessage())
                    + "；不得自行推断最终交付分支/提交状态）\n";
        }
    }

    /** 纯渲染：给定交付视图渲染可供 prompt 使用的文本（无 I/O，便于单测）。 */
    public static String render(TaskGitDeliveryView view, Map<String, Object> context) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 最终交付事实快照（服务端生成；最高优先级；与旧子任务文本冲突时以本段为准）\n");
        if (view == null) {
            sb.append("（无 Git 交付视图：任务可能不存在或交付读模型不可用；不得自行推断交付分支）\n");
            return sb.toString();
        }
        if (!view.required()) {
            sb.append("- 交付类型：非 Git 交付任务（delivery_state=")
                    .append(value(view.state())).append("）\n");
            appendWarnings(sb, view.warnings());
            return sb.toString();
        }

        TaskGitDeliveryView.Workspace ws = view.workspace();
        TaskGitDeliveryView.Changes changes = view.changes();
        TaskGitDeliveryView.Acceptance acceptance = view.acceptance();
        Map<String, Object> ctx = context == null ? Map.of() : context;

        sb.append("- 交付状态：").append(value(view.state())).append("\n");
        sb.append("- 仓库：").append(ws == null ? "未知" : value(ws.repoUrl())).append("\n");
        sb.append("- 任务交付分支：").append(ws == null ? "未知" : value(ws.branch())).append("\n");
        sb.append("- 基线分支：").append(ws == null ? "未知" : value(ws.baseBranch())).append("\n");
        sb.append("- 任务基线 baseSha：").append(changes == null ? "未知" : value(changes.baseSha())).append("\n");
        sb.append("- 最近平台边界收口 SHA：")
                .append(changes == null ? "未知" : value(changes.mergedSha())).append("\n");
        if (ws != null) {
            sb.append("- 当前任务分支 HEAD：").append(value(ws.headSha()))
                    .append("（").append(value(ws.headSubject())).append("）\n");
            sb.append("- HEAD 提交时间：").append(value(ws.headAt())).append("\n");
        } else {
            sb.append("- 当前任务分支 HEAD：未知（工作区视图不可用）\n");
        }

        String head = ws == null ? null : ws.headSha();
        String boundary = changes == null ? null : changes.mergedSha();
        if (!isBlank(head) && !isBlank(boundary)) {
            boolean matches = head.equals(boundary);
            sb.append("- 当前 HEAD 与最近平台边界收口是否一致：").append(matches ? "一致" : "不一致").append("\n");
            if (!matches) {
                sb.append("  - 约束：当前 HEAD 含最近平台边界之后的补充提交；报告必须明确写出该差异，"
                        + "不得把当前 HEAD 的补充内容写成已经平台验收/审核的事实。\n");
            }
        } else {
            sb.append("- 当前 HEAD 与最近平台边界收口是否一致：无法判定（缺少 HEAD 或发布证据）\n");
        }

        if (acceptance != null) {
            sb.append("- 任务级最新代码子任务验收类型：").append(value(acceptance.kind())).append("\n");
            sb.append("- 验收状态：").append(value(acceptance.status()))
                    .append("；退出码：").append(value(acceptance.exitCode()))
                    .append("；执行时间：").append(value(acceptance.executedAt())).append("\n");
            sb.append("- 验收命令：").append(value(acceptance.command())).append("\n");
            sb.append("- 验收 verifiedSha：").append(value(acceptance.verifiedSha())).append("\n");
            sb.append("- 验收关联 publishedSha：").append(value(acceptance.publishedSha())).append("\n");
            sb.append("- 验收一致性：").append(value(acceptance.consistency())).append("\n");
            sb.append("- 验收摘要：").append(value(acceptance.outputSummary())).append("\n");
            TaskGitDeliveryView.Reviewer reviewer = acceptance.reviewer();
            if (reviewer != null) {
                sb.append("- 最新审核结论：").append(value(reviewer.verdict()))
                        .append("；审核者：").append(value(reviewer.agentName()))
                        .append("；时间：").append(value(reviewer.at())).append("\n");
                if (!isBlank(reviewer.comment())) {
                    sb.append("- 审核意见：").append(reviewer.comment()).append("\n");
                }
            }
        } else {
            sb.append("- 任务级验收：无记录\n");
        }

        sb.append("- 执行者分支清理状态：").append(cleanupSummary(ctx)).append("\n");

        List<TaskGitDeliveryView.FileChange> files = changes == null ? List.of() : changes.files();
        sb.append("- 最终变更文件数：").append(files == null ? 0 : files.size()).append("\n");
        if (files != null && !files.isEmpty()) {
            for (int i = 0; i < files.size() && i < MAX_FILES; i++) {
                TaskGitDeliveryView.FileChange f = files.get(i);
                sb.append("  - ").append(value(f.changeType())).append(' ').append(value(f.path()))
                        .append(" (+").append(f.additions()).append("/-").append(f.deletions()).append(')')
                        .append(f.binary() ? " [binary]" : "").append("\n");
            }
            if (files.size() > MAX_FILES) {
                sb.append("  - ...（其余 ").append(files.size() - MAX_FILES)
                        .append(" 个文件；本次快照仅列前 ").append(MAX_FILES).append(" 个）\n");
            }
        }

        List<TaskGitDeliveryView.Commit> commits = changes == null ? List.of() : changes.commits();
        sb.append("- 最终提交数：").append(changes == null ? 0 : changes.commitCount()).append("\n");
        if (commits != null && !commits.isEmpty()) {
            for (int i = 0; i < commits.size() && i < MAX_COMMITS; i++) {
                TaskGitDeliveryView.Commit c = commits.get(i);
                sb.append("  - ").append(shortSha(c.sha())).append(" subTaskId=").append(value(c.subTaskId()))
                        .append(" ").append(value(c.subject())).append("\n");
            }
            if (commits.size() > MAX_COMMITS) {
                sb.append("  - ...（其余 ").append(commits.size() - MAX_COMMITS).append(" 个提交未列出）\n");
            }
        }

        List<TaskGitDeliveryView.SubTaskSummary> subTasks = view.subTasks();
        sb.append("- 子任务交付概览（共 ").append(subTasks == null ? 0 : subTasks.size()).append(" 个）：\n");
        if (subTasks != null) {
            for (int i = 0; i < subTasks.size() && i < MAX_SUBTASKS; i++) {
                TaskGitDeliveryView.SubTaskSummary st = subTasks.get(i);
                sb.append("  - #").append(value(st.subTaskId())).append(' ').append(value(st.title()))
                        .append("；status=").append(value(st.status()))
                        .append("；acceptanceKind=").append(value(st.acceptanceKind()))
                        .append("；acceptanceStatus=").append(value(st.acceptanceStatus()))
                        .append("；reviewerVerdict=").append(value(st.reviewerVerdict()))
                        .append("；publishedSha=").append(value(st.publishedSha())).append("\n");
            }
            if (subTasks.size() > MAX_SUBTASKS) {
                sb.append("  - ...（其余 ").append(subTasks.size() - MAX_SUBTASKS).append(" 个子任务未列出）\n");
            }
        }

        appendWarnings(sb, view.warnings());
        return sb.toString();
    }

    private static String cleanupSummary(Map<String, Object> context) {
        Object raw = context.get(GitExecutorBranchCleanupService.STATUS_KEY);
        String status = raw == null ? null : String.valueOf(raw);
        if (isBlank(status)) {
            return "未登记（可能为历史任务或尚未进入终态兜底；报告不得声称执行者分支已清理）";
        }
        if (GitExecutorBranchCleanupService.STATUS_DONE.equals(status)) {
            return "DONE（任务终态兜底清理已完成）";
        }
        StringBuilder sb = new StringBuilder(status);
        Object attempts = context.get(GitExecutorBranchCleanupService.ATTEMPTS_KEY);
        if (attempts != null) {
            sb.append("，attempts=").append(attempts);
        }
        Object error = context.get(GitExecutorBranchCleanupService.ERROR_KEY);
        if (error != null && !String.valueOf(error).isBlank()) {
            sb.append("，error=").append(error);
        }
        return sb.toString();
    }

    private static void appendWarnings(StringBuilder sb, List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            sb.append("- 交付读模型告警：无\n");
            return;
        }
        sb.append("- 交付读模型告警：\n");
        for (String warning : warnings) {
            sb.append("  - ").append(value(warning)).append("\n");
        }
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "—";
        }
        return sha.length() <= 12 ? sha : sha.substring(0, 12);
    }

    private static String value(Object value) {
        if (value == null) {
            return "—";
        }
        String text = String.valueOf(value);
        return text.isBlank() ? "—" : text;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String safe(String s) {
        return s == null ? "未知错误" : s;
    }
}
