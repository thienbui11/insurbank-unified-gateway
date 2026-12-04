package com.insurbank.payment.infrastructure.error;

import java.net.URI;
import java.util.Locale;
import org.slf4j.MDC;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/**
 * Dựng {@link ProblemDetail} theo RFC 9457 cho toàn service: {@code type} = {@code https://insurbank.dev/problems/<ma-loi>},
 * thuộc tính {@code code} là mã ổn định cho client lập trình theo, {@code correlationId} nếu có trong MDC. Không bao giờ
 * đưa stack trace, SQL hay tên class vào {@code detail}.
 */
public final class Problems {

    private static final String TYPE_BASE = "https://insurbank.dev/problems/";

    private Problems() {}

    /**
     * @param code mã lỗi dạng {@code UPPER_SNAKE}, VD {@code AMOUNT_MISMATCH} → type {@code .../amount-mismatch}
     */
    public static ProblemDetail of(HttpStatusCode status, String code, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_BASE + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setTitle(title);
        problem.setProperty("code", code);
        String correlationId = MDC.get("correlation_id");
        if (correlationId != null) {
            problem.setProperty("correlationId", correlationId);
        }
        return problem;
    }
}
