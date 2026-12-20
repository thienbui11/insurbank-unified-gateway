package com.insurbank.payment.adapter.in.web;

import com.insurbank.payment.application.port.in.GetBehaviorFeaturesQuery;
import com.insurbank.payment.domain.model.BehaviorFeatures;
import com.insurbank.payment.infrastructure.error.InvalidRequestException;
import com.insurbank.payment.infrastructure.error.Problems;
import java.time.LocalDate;
import java.util.regex.Pattern;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST {@code /v1/accounts} ({@code contracts/openapi/payment.yaml}): đặc trưng hành vi tài khoản cho thẩm định bồi
 * thường. Chỉ client có scope {@code accounts:behavior:read} (Policy Service) gọi được, chặn ở {@code SecurityConfig}.
 *
 * <p>Trả đúng ba số AI cần, không trả giao dịch thô (tối thiểu hóa dữ liệu). {@code accountRef} là token tài khoản; vẫn
 * không đưa vào log hay {@code detail} của lỗi.
 */
@RestController
@RequestMapping("/v1/accounts")
class AccountController {

    private static final Pattern ACCOUNT_REF = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$");

    private final GetBehaviorFeaturesQuery behaviorFeatures;

    AccountController(GetBehaviorFeaturesQuery behaviorFeatures) {
        this.behaviorFeatures = behaviorFeatures;
    }

    @GetMapping("/{accountRef}/behavior-features")
    ResponseEntity<Object> behaviorFeatures(
            @PathVariable String accountRef, @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        if (!ACCOUNT_REF.matcher(accountRef).matches()) {
            throw new InvalidRequestException("INVALID_ACCOUNT_REF", "Mã tài khoản chỉ gồm chữ, số, gạch nối, 1-64 ký tự");
        }
        return behaviorFeatures
                .behaviorFeatures(accountRef, asOf)
                .<ResponseEntity<Object>>map(f -> ResponseEntity.ok(BehaviorFeaturesResponse.of(asOf, f)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Problems.of(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Không tìm thấy",
                                "Ngân hàng không có tài khoản này")));
    }

    /** Schema {@code BehaviorFeatures}; tên field khớp {@code history.behavior} của AI. */
    record BehaviorFeaturesResponse(
            LocalDate asOf, Integer accountAgeDays, int salaryCredits3m, boolean thirdPartyCreditBeforePremium) {

        static BehaviorFeaturesResponse of(LocalDate asOf, BehaviorFeatures f) {
            return new BehaviorFeaturesResponse(
                    asOf, f.accountAgeDays(), f.salaryCredits3m(), f.thirdPartyCreditBeforePremium());
        }
    }
}
