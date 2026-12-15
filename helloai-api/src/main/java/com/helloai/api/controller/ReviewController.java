package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.helloai.api.dto.CreateReviewRequest;
import com.helloai.api.dto.review.ReviewResponse;
import com.helloai.api.interceptor.AuthInterceptor;
import com.helloai.common.base.R;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.ReviewResult;
import com.helloai.core.review.entity.ReviewRecord;
import com.helloai.core.review.service.ReviewService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/reviews")
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewService reviewService;

    @SaCheckPermission("review:add")
    @PostMapping
    public R<ReviewResponse> create(@Valid @RequestBody CreateReviewRequest request,
                                   @RequestHeader(value = "X-Agent-Id", required = false) Long agentId,
                                   HttpServletRequest httpRequest) {
        // `RV-2`：请求串直转枚举会在枚举扩值后自动接受新值（如 INCONCLUSIVE），
        // 进而落进人工审查的驳回支路。这里先做可解析性兜底，人工入口只允许通过/驳回
        // （白名单在 ReviewService#createReview 内强制，不依赖前端不传）。
        ReviewResult result;
        try {
            result = ReviewResult.valueOf(request.getResult() == null
                    ? "" : request.getResult().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BizException("不支持的人工审查结论: " + request.getResult());
        }
        if (result != ReviewResult.APPROVED && result != ReviewResult.REJECTED) {
            throw new BizException("人工审查结论仅支持 APPROVED / REJECTED");
        }

        // 修复：优先从 Header 取 reviewerAgentId；若 Header 缺失，从 AuthInterceptor 上下文取
        Long reviewerAgentId = agentId;
        if (reviewerAgentId == null) {
            Object attr = httpRequest.getAttribute(AuthInterceptor.AUTH_ID_KEY);
            if (attr instanceof Long) {
                reviewerAgentId = (Long) attr;
            } else if (attr instanceof Number) {
                reviewerAgentId = ((Number) attr).longValue();
            }
        }
        if (reviewerAgentId == null) {
            throw new BizException("无法识别审查者身份，请通过 X-Agent-Id Header 或 Bearer 认证");
        }

        int score = request.getScore() != null ? request.getScore() : 3;
        ReviewRecord record;
        if (result == ReviewResult.APPROVED) {
            // B4-2 并发闭环：校验 / 候选准备 / 审核落库事务 / git 收口整条链路由服务在任务锁内串行执行
            record = reviewService.approveManualReview(
                    request.getSubTaskId(), reviewerAgentId, score,
                    request.getIssues(), request.getComment(), request.getReworkAgentId());
        } else {
            record = reviewService.createReview(
                    request.getSubTaskId(), reviewerAgentId, result,
                    score, request.getIssues(), request.getComment(), request.getReworkAgentId());
        }
        return R.ok(toResponse(record));
    }

    @GetMapping
    public R<List<ReviewResponse>> list(@RequestParam(value = "subTaskId", required = false) Long subTaskId) {
        if (subTaskId != null) {
            return R.ok(reviewService.getBySubTaskId(subTaskId).stream().map(this::toResponse).toList());
        }
        return R.ok(reviewService.list().stream().map(this::toResponse).toList());
    }

    @GetMapping("/getById/{id}")
    public R<ReviewResponse> getById(@PathVariable("id") Long id) {
        ReviewRecord record = reviewService.getById(id);
        if (record == null) {
            return R.fail("审查记录不存在");
        }
        return R.ok(toResponse(record));
    }

    private ReviewResponse toResponse(ReviewRecord record) {
        ReviewResponse response = new ReviewResponse();
        response.setId(record.getId());
        response.setSubTaskId(record.getSubTaskId());
        response.setReviewerAgent(record.getReviewerAgentId());
        response.setResult(record.getResult());
        response.setScore(record.getScore());
        response.setIssues(record.getIssues());
        response.setComment(record.getComment());
        response.setRound(record.getRound());
        response.setCoverage(record.getCoverage());
        response.setCreateTime(record.getCreateTime());
        response.setUpdateTime(record.getUpdateTime());
        response.setRemark(record.getRemark());
        return response;
    }
}
