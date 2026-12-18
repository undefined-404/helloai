package com.helloai.api.advice;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.exception.NotRoleException;
import com.helloai.common.base.BizException;
import com.helloai.common.base.R;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public R<Void> handleBizException(BizException e, HttpServletRequest request, HttpServletResponse response) {
        log.warn("业务异常: code={}, message={}", e.getCode(), e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, e.getMessage());
            return null;
        }
        if (e.getCode() == 401) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return R.fail(401, e.getMessage());
        }
        if (e.getCode() == 403) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return R.fail(403, e.getMessage());
        }
        if (e.getCode() != null && e.getCode() >= 400 && e.getCode() < 600) {
            response.setStatus(e.getCode());
        }
        return R.fail(e.getCode(), e.getMessage());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public R<Void> handleNotFound(NoResourceFoundException e, HttpServletRequest request, HttpServletResponse response) {
        log.debug("资源不存在: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, "请求的接口不存在");
            return null;
        }
        return R.fail(404, "请求的接口不存在");
    }

    /** Sa-Token 未登录：会话缺失/过期（@SaCheckPermission 等注解鉴权触发）→ HTTP 401。 */
    @ExceptionHandler(NotLoginException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public R<Void> handleNotLogin(NotLoginException e, HttpServletRequest request, HttpServletResponse response) {
        log.debug("Sa-Token 未登录: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, "登录已过期，请重新登录");
            return null;
        }
        return R.fail(401, "登录已过期，请重新登录");
    }

    /** Sa-Token 权限不足：@SaCheckPermission 校验失败 → HTTP 403。 */
    @ExceptionHandler(NotPermissionException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public R<Void> handleNotPermission(NotPermissionException e, HttpServletRequest request, HttpServletResponse response) {
        log.debug("Sa-Token 权限不足: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, "无权限执行该操作");
            return null;
        }
        return R.fail(403, "无权限执行该操作");
    }

    /**
     * Sa-Token 角色不足：{@code @SaCheckRole} 校验失败 → HTTP 403。
     *
     * <p>此前无专属 handler，{@link NotRoleException} 会落到 {@link #handleException} 兜底成
     * HTTP 500 +「服务内部错误」+ 服务端 ERROR 堆栈 —— 但它是**授权失败（客户端问题）**，
     * 与「平台故障」语义相反：调用方无法判断是自己账号缺角色（可换账号/申请授权）
     * 还是平台挂了（该重试/上报）。与 {@link NotPermissionException} 同口径归 403。</p>
     */
    @ExceptionHandler(NotRoleException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public R<Void> handleNotRole(NotRoleException e, HttpServletRequest request, HttpServletResponse response) {
        log.debug("Sa-Token 角色不足: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, "当前账号角色无权执行该操作");
            return null;
        }
        return R.fail(403, "当前账号角色无权执行该操作");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public R<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException e,
                                            HttpServletRequest request, HttpServletResponse response) {
        log.debug("请求方法不支持: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, "请求方法不支持");
            return null;
        }
        return R.fail(405, "请求方法不支持");
    }

    /**
     * multipart 上传超限：{@code spring.servlet.multipart.max-file-size}（默认 8MB）被突破时
     * 容器抛出 {@link MaxUploadSizeExceededException}。
     *
     * <p>此前无专属 handler，落入 {@link #handleException} 兜底成 HTTP 500 +「服务内部错误」，
     * 外部 Agent 无法区分「文件过大（客户端问题，不该重试）」与「平台故障（应上报）」——
     * 属静默语义失败（P1-1，L4 复测暴露）。现按 RFC 9110 → <b>413 Payload Too Large</b>。</p>
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public R<Void> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException e,
                                               HttpServletRequest request, HttpServletResponse response) {
        // 兜底提示不泄露服务端真实上限（该值随部署配置变化，且属服务端内部信息）
        String message = "上传文件超过大小上限";
        log.warn("上传超限: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(413, message);
    }

    /**
     * multipart 解析失败（缺 file part、Content-Type 非 multipart、multipart 体损坏等）：
     * 均由 Spring 抛出 {@link MultipartException} 或其子类。
     *
     * <p>此前同样兜底成 500。现归为客户端请求错误 → <b>400 Bad Request</b>。
     * 注：{@link MaxUploadSizeExceededException} 是 {@code MultipartException} 子类，
     * 因更具体而由 {@link #handleMaxUploadSizeExceeded} 优先命中（413），不会落到本分支。</p>
     */
    @ExceptionHandler(MultipartException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMultipartException(MultipartException e,
                                            HttpServletRequest request, HttpServletResponse response) {
        String message = "multipart 请求格式非法（请以 multipart/form-data 提交，且包含所需文件字段）";
        log.warn("multipart 解析失败: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(400, message);
    }

    /** 缺 multipart part（如未携带 {@code file} 字段）：客户端错误 → <b>400 Bad Request</b>。 */
    @ExceptionHandler(MissingServletRequestPartException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMissingPart(MissingServletRequestPartException e,
                                     HttpServletRequest request, HttpServletResponse response) {
        String message = "缺少必需的上传字段: " + e.getRequestPartName();
        log.debug("缺少 multipart part: {}", message);
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(400, message);
    }

    /**
     * 缺必需查询/表单参数（如 {@code subTaskId} 未携带）：客户端错误 → <b>400 Bad Request</b>。
     * 此前无专属 handler，被 {@link #handleException} 兜底成 500。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMissingParameter(MissingServletRequestParameterException e,
                                          HttpServletRequest request, HttpServletResponse response) {
        String message = "缺少必需参数: " + e.getParameterName();
        log.debug("缺少请求参数: {}", message);
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(400, message);
    }

    /**
     * Content-Type 不受支持（如上传端点要求 {@code multipart/form-data} 却提交 JSON）：
     * Spring 抛 {@link HttpMediaTypeNotSupportedException} → <b>415 Unsupported Media Type</b>。
     * 此前被兜底成 500。
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public R<Void> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException e,
                                               HttpServletRequest request, HttpServletResponse response) {
        String message = "不支持的 Content-Type，请使用: " + e.getContentType();
        log.debug("Content-Type 不支持: {}", message);
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(415, message);
    }

    /**
     * 路径/查询参数<b>类型不匹配</b>（如 {@code /api/attachments/deleteById/{id}} 的 {@code id} 传非数字）：
     * Spring 抛 {@link MethodArgumentTypeMismatchException} → <b>400 Bad Request</b>。
     * 此前被 {@link #handleException} 兜底成 500，客户端拿到「服务内部错误」无法判断是自己传错参数，
     * 属参数校验盲区（与 P1-1 上传端点同类问题，随 ① 删除通道一并收口）。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleTypeMismatch(MethodArgumentTypeMismatchException e,
                                      HttpServletRequest request, HttpServletResponse response) {
        String message = "参数类型不合法: " + e.getName();
        log.debug("参数类型不匹配: {}", e.getMessage());
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(400, message);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleIllegalArgument(IllegalArgumentException e,
                                         HttpServletRequest request, HttpServletResponse response) {
        if (sseRequest(request)) {
            writeSseError(request, response, e.getMessage());
            return null;
        }
        return R.fail(e.getMessage());
    }

    /** @Valid @RequestBody 校验失败：HTTP 400 + 首条字段错误消息（此前被 Exception 兜底成 500）。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
                                                HttpServletRequest request, HttpServletResponse response) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(FieldError::getDefaultMessage)
                .orElse("参数校验失败");
        log.debug("参数校验失败: {}", message);
        if (sseRequest(request)) {
            writeSseError(request, response, message);
            return null;
        }
        return R.fail(400, message);
    }

    /**
     * 异步响应已不可用：客户端先断开长连接后，SSE 心跳 / 完成回调再写帧时由容器抛出。
     * 属于连接收敛的正常路径，不按系统异常记 ERROR（响应已失效，也无 error 帧可写）。
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleAsyncRequestNotUsable(AsyncRequestNotUsableException e) {
        log.debug("异步响应已不可用（客户端断开）: {}", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleException(Exception e, HttpServletRequest request, HttpServletResponse response) {
        // SSE 响应已提交后的 IOException = 客户端/代理断开（心跳或完成回调写帧失败），
        // 容器记录异步写错误后以错误分派重抛。属连接收敛的正常路径：不记系统异常，也无帧可写。
        if (e instanceof IOException && sseRequest(request) && response.isCommitted()) {
            log.debug("SSE 连接已断开，写帧失败按收敛处理: {}", e.getMessage());
            return null;
        }
        log.error("系统异常", e);
        if (sseRequest(request)) {
            writeSseError(request, response, "服务内部错误，请联系管理员");
            return null;
        }
        return R.fail("服务内部错误，请联系管理员");
    }

    /**
     * SSE 请求判定（三通道命中任一即视为 SSE 异常场景）：
     * <ol>
     *   <li>{@code ASYNC} 分派——SseEmitter 已返回，响应已进入 text/event-stream 模式；</li>
     *   <li>{@code Accept} 头携带 {@code text/event-stream}——前端 chatStream.ts 已显式声明；</li>
     *   <li>{@code Content-Type} 携带 {@code text/event-stream}——握手/SSE 上行场景兜底。</li>
     * </ol>
     */
    private boolean sseRequest(HttpServletRequest request) {
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
            return true;
        }
        return request.getContentType() != null && request.getContentType().contains(MediaType.TEXT_EVENT_STREAM_VALUE);
    }

    /**
     * SSE 场景错误响应：写 {@code event:error} 帧（HTTP 保持 200，与前端 chatStream.ts
     * 的 SSE 事件协议对齐，onError 收敛为可提示文案）。
     *
     * <p>为何不能返回 {@code R} 对象：SSE 接口 {@code produces=text/event-stream}，容器找不到
     * {@code R} 的 converter，会抛 {@code HttpMessageNotWritableException} 二次异常（本次 bug 的直接诱因）。</p>
     *
     * <p>响应已提交（SseEmitter 已开始发帧）时放弃改写：连读已建立的流，错误已无表达通道，只记日志。</p>
     */
    private void writeSseError(HttpServletRequest request, HttpServletResponse response, String message) {
        try {
            if (response.isCommitted()) {
                log.warn("SSE 请求异常但响应已提交，放弃写 error 帧: {}", message);
                return;
            }
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            // SSE data 行不允许裸换行，压平为单行
            String safe = message == null || message.isBlank()
                    ? "服务内部错误"
                    : message.replace("\r", " ").replace("\n", " ");
            response.getWriter().write("event:error\ndata:" + safe + "\n\n");
            response.getWriter().flush();
        } catch (IOException ex) {
            log.warn("SSE error 帧写入失败: {}", ex.getMessage());
        }
    }
}
