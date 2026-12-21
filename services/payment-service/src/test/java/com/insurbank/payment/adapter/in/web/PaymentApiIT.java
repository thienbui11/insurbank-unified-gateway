package com.insurbank.payment.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code POST /v1/payments} end-to-end qua HTTP (MockMvc + JWT giả), PostgreSQL, Redis và ngân hàng giả lập thật.
 * Bằng chứng cho ADR-0006 (idempotency), ADR-0013 (MANUAL_API thu lại kỳ FAILED) và Q1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class PaymentApiIT extends AbstractPaymentIT {

    private static final String PREMIUM = "250000";
    private static final String CLIENT = "teller-app";
    private static final String COLLECT_SCOPE = "SCOPE_payments:collect";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private ExecuteAutoDebitUseCase autoDebit;

    @Autowired
    private PaymentPersistencePort payments;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private PlatformTransactionManager txManager;

    @Test
    @DisplayName("Auto-debit hết tiền → nạp tiền → API thu lại 201; gửi lại cùng khóa trả y hệt; khác nội dung 422")
    void recollectsFailedInstallmentAndReplaysByIdempotencyKey() throws Exception {
        Installment inst = failedInstallment("100000");
        topUp(inst.account(), "500000");
        String key = newKey();

        MockHttpServletResponse first = mvc.perform(create(key, inst.scheduleId(), PREMIUM, CLIENT))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", startsWith("/v1/payments/")))
                .andExpect(header().string(PaymentController.REPLAYED, "false"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channel").value("MANUAL_API"))
                .andExpect(jsonPath("$.amount.amount").value("250000.00"))
                .andReturn()
                .getResponse();
        String paymentId = json.readTree(first.getContentAsString()).get("id").asText();

        // Client không nhận được response, gửi lại đúng request: trả lại y hệt, không trừ thêm
        mvc.perform(create(key, inst.scheduleId(), "250000.00", CLIENT))
                .andExpect(status().isCreated())
                .andExpect(header().string(PaymentController.REPLAYED, "true"))
                .andExpect(jsonPath("$.id").value(paymentId));

        // Cùng khóa nhưng nội dung khác
        mvc.perform(create(key, inst.scheduleId(), "300000", CLIENT))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        // Khóa mới cho kỳ đã thu
        mvc.perform(create(newKey(), inst.scheduleId(), PREMIUM, CLIENT))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSTALLMENT_ALREADY_PAID"))
                .andExpect(jsonPath("$.type").value("https://insurbank.dev/problems/installment-already-paid"));

        assertThat(balanceOf(inst.account())).as("600000 - 250000, trừ đúng một lần").isEqualByComparingTo("350000");
        assertThat(jdbc.queryForList(
                        "SELECT event_type || ':' || (payload ->> 'channel') FROM payment.outbox_event"
                                + " WHERE payload ->> 'premiumScheduleId' = ? ORDER BY created_at",
                        String.class,
                        inst.scheduleId().toString()))
                .containsExactly("PaymentFailed:AUTO_DEBIT", "PaymentSucceeded:MANUAL_API");

        mvc.perform(get("/v1/payments/" + paymentId).with(collector(CLIENT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    @Test
    @DisplayName("20 request song song cùng Idempotency-Key: trừ đúng một lần, mọi response là 201 cùng payment hoặc 409")
    void concurrentRequestsWithSameKeyChargeOnce() throws Exception {
        Installment inst = failedInstallment("100000");
        topUp(inst.account(), "500000");
        String key = newKey();

        List<MockHttpServletResponse> responses = runConcurrently(20, i -> create(key, inst.scheduleId(), PREMIUM, CLIENT));

        assertThat(responses).allSatisfy(r -> assertThat(r.getStatus()).isIn(201, 409));
        assertThat(responses).filteredOn(r -> r.getStatus() == 201).isNotEmpty();
        assertThat(responses.stream()
                        .filter(r -> r.getStatus() == 201)
                        .map(this::idOf)
                        .distinct())
                .hasSize(1);
        assertThat(balanceOf(inst.account())).isEqualByComparingTo("350000");
        assertThat(manualPayments(inst.scheduleId())).isEqualTo(1);
    }

    @Test
    @DisplayName("20 request song song khác khóa cho cùng kỳ: đúng 1 payment MANUAL_API, số dư trừ 1 lần")
    void concurrentRequestsWithDifferentKeysChargeOnce() throws Exception {
        Installment inst = failedInstallment("100000");
        topUp(inst.account(), "500000");

        List<MockHttpServletResponse> responses =
                runConcurrently(20, i -> create(newKey(), inst.scheduleId(), PREMIUM, CLIENT));

        assertThat(responses).filteredOn(r -> r.getStatus() == 201).hasSize(1);
        assertThat(responses).allSatisfy(r -> assertThat(r.getStatus()).isIn(201, 409));
        assertThat(balanceOf(inst.account())).isEqualByComparingTo("350000");
        assertThat(manualPayments(inst.scheduleId())).isEqualTo(1);
    }

    @Test
    @DisplayName("Thu tay và tra payment cần scope payments:collect: token chỉ có claims:* bị 403, không trừ tiền")
    void shouldRequireCollectScopeForManualPaymentAndLookup() throws Exception {
        Installment inst = failedInstallment("100000");
        topUp(inst.account(), "500000");
        JwtRequestPostProcessor claimsOfficer = jwt().jwt(j -> j.claim("azp", "insurbank-web"))
                .authorities(new SimpleGrantedAuthority("SCOPE_claims:submit"),
                        new SimpleGrantedAuthority("SCOPE_claims:approve"));
        String key = newKey();

        mvc.perform(post("/v1/payments")
                        .with(claimsOfficer)
                        .header(PaymentController.IDEMPOTENCY_KEY, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(inst.scheduleId(), PREMIUM)))
                .andExpect(status().isForbidden());

        assertThat(balanceOf(inst.account())).as("không trừ tiền").isEqualByComparingTo("600000");
        assertThat(manualPayments(inst.scheduleId())).isZero();
        assertThat(count("SELECT count(*) FROM payment.idempotency_key WHERE idem_key = ?", key))
                .as("403 ở filter, trước use case: không ghi khóa idempotency")
                .isZero();

        String paymentId = idOf(mvc.perform(create(newKey(), inst.scheduleId(), PREMIUM, CLIENT))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse());
        mvc.perform(get("/v1/payments/" + paymentId).with(claimsOfficer)).andExpect(status().isForbidden());
        mvc.perform(get("/v1/payments/" + paymentId).with(collector(CLIENT))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("Q1 mặc định: kỳ đang có lần thu PROCESSING thì API không thu chồng (409)")
    void installmentBeingCollectedIsRejectedPerQ1() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        UUID scheduleId = UUID.randomUUID();
        Instant now = Instant.now();
        Payment pending = Payment.initiate(
                ids.newId(),
                new InstallmentCharge(UUID.randomUUID(), scheduleId, 1, "CUS-IT", account, Money.of(PREMIUM, "VND")),
                PaymentChannel.AUTO_DEBIT,
                "autodebit:" + scheduleId + ":1",
                now);
        new TransactionTemplate(txManager).execute(s -> payments.update(
                payments.insert(pending).markProcessing(now), PaymentStatus.PENDING));

        mvc.perform(create(newKey(), scheduleId, PREMIUM, CLIENT))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_IN_PROGRESS"));
        assertThat(balanceOf(account)).isEqualByComparingTo("1000000");
    }

    @Test
    void rejectsInstallmentNeverCollectedAndWrongAmount() throws Exception {
        mvc.perform(create(newKey(), UUID.randomUUID(), PREMIUM, CLIENT))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSTALLMENT_NOT_COLLECTABLE"));

        Installment inst = failedInstallment("100000");
        mvc.perform(create(newKey(), inst.scheduleId(), "240000", CLIENT))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("AMOUNT_MISMATCH"));
    }

    @Test
    @DisplayName("Khóa idempotency thuộc về client trong JWT: client khác dùng cùng khóa không nhận được response của client kia")
    void idempotencyKeyIsScopedToJwtClient() throws Exception {
        Installment inst = failedInstallment("100000");
        topUp(inst.account(), "500000");
        String key = newKey();

        mvc.perform(create(key, inst.scheduleId(), PREMIUM, CLIENT)).andExpect(status().isCreated());
        mvc.perform(create(key, inst.scheduleId(), PREMIUM, "mobile-app"))
                .andExpect(status().isConflict())
                .andExpect(header().string(PaymentController.REPLAYED, "false"))
                .andExpect(jsonPath("$.code").value("INSTALLMENT_ALREADY_PAID"));
    }

    @Test
    void rejectsBadRequestsWithProblemDetails() throws Exception {
        UUID scheduleId = UUID.randomUUID();
        mvc.perform(post("/v1/payments")
                        .with(collector(CLIENT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(scheduleId, PREMIUM)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_REQUIRED_INPUT"));

        mvc.perform(create("short", scheduleId, PREMIUM, CLIENT))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IDEMPOTENCY_KEY"));

        mvc.perform(create(newKey(), scheduleId, "12.345", CLIENT))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(post("/v1/payments")
                        .header(PaymentController.IDEMPOTENCY_KEY, newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(scheduleId, PREMIUM)))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/v1/payments/" + UUID.randomUUID()).with(collector(CLIENT)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }

    // ------------------------------------------------------------------ hỗ trợ

    private record Installment(UUID scheduleId, String account) {}

    /** Kỳ phí mà auto-debit đã thu thất bại (hết tiền). */
    private Installment failedInstallment(String balance) {
        String account = openAccount(balance, "ACTIVE");
        UUID scheduleId = UUID.randomUUID();
        AutoDebitResult result = autoDebit.execute(ExecuteAutoDebitCommand.of(
                UUID.randomUUID(),
                UUID.randomUUID(),
                scheduleId,
                1,
                1,
                "CUS-IT",
                account,
                Money.of(PREMIUM, "VND")));
        assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
        return new Installment(scheduleId, account);
    }

    private MockHttpServletRequestBuilder create(String key, UUID scheduleId, String amount, String client) {
        return post("/v1/payments")
                .with(collector(client))
                .header(PaymentController.IDEMPOTENCY_KEY, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(scheduleId, amount));
    }

    /** Token của người thu tay (vai trò {@code payments-collector} trong Keycloak) qua client {@code client}. */
    private static JwtRequestPostProcessor collector(String client) {
        return jwt().jwt(j -> j.claim("azp", client)).authorities(new SimpleGrantedAuthority(COLLECT_SCOPE));
    }

    private static String body(UUID scheduleId, String amount) {
        return """
                {"premiumScheduleId": "%s", "amount": {"amount": "%s", "currency": "VND"}}
                """.formatted(scheduleId, amount);
    }

    private static String newKey() {
        return "it-" + UUID.randomUUID();
    }

    private interface RequestFactory {
        MockHttpServletRequestBuilder build(int i);
    }

    private List<MockHttpServletResponse> runConcurrently(int threads, RequestFactory requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                MockHttpServletRequestBuilder request = requests.build(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return mvc.perform(request).andReturn().getResponse();
                }));
            }
            start.countDown();
            List<MockHttpServletResponse> responses = new ArrayList<>();
            for (Future<MockHttpServletResponse> f : futures) {
                responses.add(f.get(60, TimeUnit.SECONDS));
            }
            return responses;
        }
    }

    private String idOf(MockHttpServletResponse response) {
        try {
            JsonNode node = json.readTree(response.getContentAsString());
            return node.get("id").asText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int manualPayments(UUID scheduleId) {
        return count(
                "SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ? AND channel = 'MANUAL_API'",
                scheduleId);
    }
}
