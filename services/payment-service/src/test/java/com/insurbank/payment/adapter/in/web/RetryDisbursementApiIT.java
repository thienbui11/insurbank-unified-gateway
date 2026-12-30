package com.insurbank.payment.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** {@code POST /v1/disbursements/{id}/retry} qua HTTP (MockMvc + JWT giả), PostgreSQL và ngân hàng giả lập thật. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class RetryDisbursementApiIT extends AbstractPaymentIT {

    private static final String REVIEWER = "8f3c2a10-0000-4000-8000-00000000beef";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ExecuteDisbursementUseCase disburse;

    @MockitoSpyBean
    private CoreBankPort coreBank;

    @Test
    @DisplayName("Chi lại thành công: 201, lệnh mới trỏ về lệnh cũ; bấm lần hai nhận lại đúng lệnh đó")
    void retriesFailedPayoutAndReplaysSecondCall() throws Exception {
        String account = openAccount("0", "FROZEN");
        String claimId = claimId();
        DisbursementResult failed = approve(claimId, account);
        assertThat(failed.status()).isEqualTo(DisbursementStatus.FAILED);
        unfreeze(account);

        String body = mvc.perform(retry(failed.disbursementId()).with(approver()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.claimId").value(claimId))
                .andExpect(jsonPath("$.amount.amount").value("8000000.00"))
                .andExpect(jsonPath("$.retryOf").value(failed.disbursementId().toString()))
                .andExpect(jsonPath("$.requestedBy").doesNotExist())
                .andExpect(content().string(not(containsString(REVIEWER))))
                .andExpect(content().string(not(containsString(account))))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String retryId = JsonPath.read(body, "$.id");

        assertThat(retryId).isNotEqualTo(failed.disbursementId().toString());
        assertThat(jdbc.queryForObject(
                        "SELECT requested_by FROM payment.disbursement WHERE id = ?::uuid", String.class, retryId))
                .as("biết ai đã bấm")
                .isEqualTo(REVIEWER);

        mvc.perform(retry(failed.disbursementId()).with(approver()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(retryId));
        assertThat(balanceOf(account)).isEqualByComparingTo("8000000");

        mvc.perform(get("/v1/disbursements").param("claimId", claimId).with(approver()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(retryId))
                .andExpect(jsonPath("$.items[0].retryOf").value(failed.disbursementId().toString()))
                .andExpect(jsonPath("$.items[1].id").value(failed.disbursementId().toString()))
                .andExpect(jsonPath("$.items[1].status").value("FAILED"))
                .andExpect(jsonPath("$.items[1].retryOf").isEmpty());
    }

    @Test
    @DisplayName("Ngân hàng mất phản hồi: 202 UNKNOWN; chi lại chính lệnh đó bị 409 vì tiền có thể đã đi")
    void answersAcceptedWhenBankDoesNotRespond() throws Exception {
        String account = openAccount("0", "FROZEN");
        DisbursementResult failed = approve(claimId(), account);
        doThrow(new QueryTimeoutException("core bank response lost")).when(coreBank).credit(any());

        String body = mvc.perform(retry(failed.disbursementId()).with(approver()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        doCallRealMethod().when(coreBank).credit(any());
        mvc.perform(retry(failed.disbursementId()).with(approver()))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        mvc.perform(retry(UUID.fromString(JsonPath.read(body, "$.id"))).with(approver()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYOUT_IN_PROGRESS"));
    }

    @Test
    void refusesToRetryPaidClaim() throws Exception {
        DisbursementResult paid = approve(claimId(), openAccount("0", "ACTIVE"));

        mvc.perform(retry(paid.disbursementId()).with(approver()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CLAIM_ALREADY_PAID"))
                .andExpect(jsonPath("$.type").value("https://insurbank.dev/problems/claim-already-paid"));
    }

    @Test
    void reportsUnknownOrMalformedId() throws Exception {
        mvc.perform(retry(UUID.randomUUID()).with(approver()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("DISBURSEMENT_NOT_FOUND"));
        mvc.perform(post("/v1/disbursements/not-a-uuid/retry").with(approver())).andExpect(status().isBadRequest());
    }

    @Test
    void requiresToken() throws Exception {
        mvc.perform(retry(UUID.randomUUID())).andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCOPE_claims:submit", "SCOPE_claims:approve:auto", "SCOPE_payments:collect"})
    @DisplayName("Chỉ người duyệt hồ sơ được chi lại: người nộp, máy duyệt tự động, người thu phí đều bị 403")
    void forbidsEveryoneButApprovers(String authority) throws Exception {
        String account = openAccount("0", "FROZEN");
        String claimId = claimId();
        DisbursementResult failed = approve(claimId, account);
        unfreeze(account);

        mvc.perform(retry(failed.disbursementId()).with(jwt().authorities(new SimpleGrantedAuthority(authority))))
                .andExpect(status().isForbidden());

        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(1);
        assertThat(balanceOf(account)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Token không có sub, sub rỗng hay dài hơn cột requested_by: 400, không phải 500; không tạo lệnh chi")
    void rejectsTokenWithoutUsableSubject() throws Exception {
        String claimId = claimId();
        DisbursementResult failed = approve(claimId, openAccount("0", "FROZEN"));

        for (JwtRequestPostProcessor token : new JwtRequestPostProcessor[] {
            jwt().jwt(j -> j.claims(c -> c.remove("sub")).claim("azp", "insurbank-web")),
            jwt().jwt(j -> j.subject(" ")),
            jwt().jwt(j -> j.subject("s".repeat(65)))
        }) {
            mvc.perform(retry(failed.disbursementId())
                            .with(token.authorities(new SimpleGrantedAuthority("SCOPE_claims:approve"))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_CLIENT"));
        }
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ hỗ trợ

    private static MockHttpServletRequestBuilder retry(UUID id) {
        return post("/v1/disbursements/" + id + "/retry");
    }

    private static JwtRequestPostProcessor approver() {
        return jwt().jwt(j -> j.subject(REVIEWER)).authorities(new SimpleGrantedAuthority("SCOPE_claims:approve"));
    }

    private DisbursementResult approve(String claimId, String account) {
        return disburse.execute(ExecuteDisbursementCommand.ofApprovedClaim(
                UUID.randomUUID(), claimId, UUID.randomUUID(), account, Money.of("8000000", "VND"), "APPROVE", 12));
    }

    private void unfreeze(String account) {
        jdbc.update("UPDATE mock_core_bank.account SET status = 'ACTIVE' WHERE account_ref = ?", account);
    }

    private static String claimId() {
        return "CLM-IT-RA-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}
