package com.insurbank.policy.adapter.out.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * {@code GET /v1/accounts/{accountRef}/behavior-features?asOf=} của Payment Service ({@code contracts/openapi/payment.yaml})
 * bằng token client-credentials của Policy (scope {@code accounts:behavior:read}).
 *
 * <p>404 (Payment không có tài khoản) và 400 (mã tham chiếu sai dạng) là "không có dữ liệu", trả rỗng để job thẩm định
 * không có dữ liệu ngân hàng ngay, không thử lại; lỗi mạng, 5xx, 429, token là tạm thời.
 */
public class PaymentBehaviorClient implements BehaviorFeaturesPort {

    static final String SERVICE = "payment-service";
    private static final Logger log = LoggerFactory.getLogger(PaymentBehaviorClient.class);

    private final RestClient http;
    private final CircuitBreaker breaker;
    private final ObjectMapper json;

    public PaymentBehaviorClient(RestClient http, CircuitBreaker breaker, ObjectMapper json) {
        this.http = Objects.requireNonNull(http);
        this.breaker = Objects.requireNonNull(breaker);
        this.json = Objects.requireNonNull(json);
    }

    @Override
    public Optional<BehaviorFeatures> features(String accountRef, LocalDate asOf) {
        try {
            return breaker.executeSupplier(() -> {
                try {
                    return fetch(accountRef, asOf);
                } catch (RestClientException | OAuth2AuthorizationException e) {
                    throw new ExternalServiceUnavailableException(SERVICE, null, e);
                }
            });
        } catch (CallNotPermittedException e) {
            throw new ExternalServiceUnavailableException(SERVICE, null, e);
        }
    }

    private Optional<BehaviorFeatures> fetch(String accountRef, LocalDate asOf) {
        return http.get()
                .uri("/v1/accounts/{accountRef}/behavior-features?asOf={asOf}", accountRef, asOf)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    String text = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
                    if (status == 404 || status == 400) {
                        // Không log accountRef đầy đủ: là token tài khoản, vẫn coi là dữ liệu nhạy cảm
                        log.warn("Payment trả {} cho đặc trưng hành vi, coi như không có dữ liệu ngân hàng", status);
                        return Optional.<BehaviorFeatures>empty();
                    }
                    if (status != 200) {
                        throw new ExternalServiceUnavailableException(SERVICE, null,
                                new IllegalStateException("HTTP " + status));
                    }
                    return Optional.of(parse(text));
                });
    }

    private BehaviorFeatures parse(String text) throws IOException {
        JsonNode node = json.readTree(text);
        JsonNode age = node.path("accountAgeDays");
        JsonNode salary = node.path("salaryCredits3m");
        JsonNode thirdParty = node.path("thirdPartyCreditBeforePremium");
        if (!salary.isInt() || !thirdParty.isBoolean() || !(age.isInt() || age.isNull())) {
            throw new RestClientException("Payment trả đặc trưng hành vi sai hợp đồng");
        }
        return new BehaviorFeatures(age.isNull() ? null : age.intValue(), salary.intValue(),
                thirdParty.booleanValue());
    }
}
