package com.insurbank.policy.infrastructure.error;

import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Lỗi HTTP theo RFC 9457 cho toàn service. Lỗi đầu vào chỉ nêu tên field sai, không lặp lại giá trị client gửi (có thể
 * chứa dữ liệu nhạy cảm); lỗi không lường trước trả 500 chung chung, chi tiết chỉ nằm trong log.
 */
@RestControllerAdvice
class ProblemDetailsHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsHandler.class);

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String fields = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> e.getField())
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        return ResponseEntity.badRequest()
                .body(Problems.of(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Dữ liệu không hợp lệ",
                        "Field không hợp lệ: " + fields));
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return ResponseEntity.badRequest()
                .body(Problems.of(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Body không đọc được",
                        "Body phải là JSON đúng schema"));
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(
            ServletRequestBindingException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        // Chủ yếu là thiếu header bắt buộc (Idempotency-Key)
        return ResponseEntity.badRequest()
                .body(Problems.of(HttpStatus.BAD_REQUEST, "MISSING_REQUIRED_INPUT", "Thiếu dữ liệu bắt buộc",
                        ex.getBody().getDetail()));
    }

    /** Ảnh vượt {@code spring.servlet.multipart.max-file-size}: Spring chặn trước controller, trả cùng mã như controller. */
    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(
            MaxUploadSizeExceededException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Problems.of(HttpStatus.PAYLOAD_TOO_LARGE, "IMAGE_TOO_LARGE", "Ảnh quá lớn", "Ảnh tối đa 5 MB"));
    }

    @ExceptionHandler(InvalidRequestException.class)
    ResponseEntity<Object> invalidRequest(InvalidRequestException ex) {
        return ResponseEntity.badRequest()
                .body(Problems.of(HttpStatus.BAD_REQUEST, ex.code(), "Dữ liệu không hợp lệ", ex.getMessage()));
    }

    /**
     * Hai request đồng thời đụng unique của V5 mà khóa hợp đồng không tuần tự hóa được (cùng khóa idempotency cho hai
     * hợp đồng khác nhau), hoặc version đổi. Transaction đã rollback, không có gì được ghi: client gửi lại sẽ nhận kết
     * quả đã lưu hoặc lỗi rõ ràng.
     */
    @ExceptionHandler({DuplicateKeyException.class, OptimisticLockingFailureException.class})
    ResponseEntity<Object> concurrentRequest(RuntimeException ex) {
        log.warn("Xung đột với request đồng thời: {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(HttpStatus.CONFLICT, "CONCURRENT_REQUEST", "Xung đột với request khác",
                        "Một request khác vừa ghi cùng dữ liệu, vui lòng gửi lại"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception ex) {
        log.error("Lỗi không lường trước khi xử lý request", ex);
        return ResponseEntity.internalServerError()
                .body(Problems.of(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Lỗi hệ thống",
                        "Có lỗi xảy ra, vui lòng thử lại"));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, @Nullable Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        // Các lỗi Spring MVC còn lại (405, 415, 404 route...): giữ mã HTTP, chuẩn hóa type/code
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail pd
                && "about:blank".equals(pd.getType().toString())) {
            HttpStatus status = HttpStatus.resolve(statusCode.value());
            String code = status == null ? "HTTP_" + statusCode.value() : status.name();
            return ResponseEntity.status(statusCode)
                    .headers(response.getHeaders())
                    .body(Problems.of(statusCode, code, pd.getTitle(), pd.getDetail()));
        }
        return response;
    }
}
