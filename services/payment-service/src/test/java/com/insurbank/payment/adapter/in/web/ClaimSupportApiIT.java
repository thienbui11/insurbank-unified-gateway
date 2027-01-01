package com.insurbank.payment.adapter.in.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Hai endpoint Payment phục vụ luồng bồi thường Tuần 10, qua HTTP (MockMvc + JWT giả), PostgreSQL và ngân hàng giả lập
 * thật: đặc trưng hành vi trên sổ cái giống hệt seed H5, và trạng thái chi theo claim.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class ClaimSupportApiIT extends AbstractPaymentIT {

    private static final String BEHAVIOR_SCOPE = "SCOPE_accounts:behavior:read";
    private static final String SUBMIT_SCOPE = "SCOPE_claims:submit";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ExecuteDisbursementUseCase disbursements;

    @Test
    @DisplayName("Sổ cái H5 (seed): tài khoản 39 ngày, không lương, tiền cá nhân vào 2 ngày trước khi trừ phí")
    void computesH5BehaviorFeaturesFromLedger() throws Exception {
        String account = accountOpenedOn("2026-09-15");
        // Giống mock-data/seed/payment_seed.sql, sổ cái CUS-00932
        book(account, "C", "15000000", "TRANSFER_IN", "2026-09-18T11:02:00+07:00");
        book(account, "C", "20000000", "TRANSFER_IN", "2026-09-18T11:47:00+07:00");
        book(account, "D", "34800000", "PREMIUM", "2026-09-20T09:15:12+07:00");
        book(account, "D", "150000", "FEE", "2026-10-02T08:00:00+07:00");

        mvc.perform(behavior(account, "2026-10-24").with(jwt().authorities(new SimpleGrantedAuthority(BEHAVIOR_SCOPE))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asOf").value("2026-10-24"))
                .andExpect(jsonPath("$.accountAgeDays").value(39))
                .andExpect(jsonPath("$.salaryCredits3m").value(0))
                .andExpect(jsonPath("$.thirdPartyCreditBeforePremium").value(true));
    }

    @Test
    @DisplayName("Cửa sổ 3 tháng tính theo ngày giờ Việt Nam, không theo ngày UTC")
    void countsSalaryByBusinessDateInVietnamTime() throws Exception {
        String account = accountOpenedOn(null);
        // 23:30 ngày 23/07 giờ VN: ngày trước đầu cửa sổ (24/07), dù UTC vẫn là 23/07
        book(account, "C", "32000000", "SALARY", "2026-07-23T23:30:00+07:00");
        // 00:10 ngày 24/07 giờ VN = 17:10 ngày 23/07 UTC: vẫn là ngày đầu cửa sổ
        book(account, "C", "32000000", "SALARY", "2026-07-24T00:10:00+07:00");
        book(account, "C", "32000000", "SALARY", "2026-09-05T10:00:00+07:00");
        // Ngày 24/10 giờ VN tính, 00:05 ngày 25/10 giờ VN thì không
        book(account, "C", "32000000", "SALARY", "2026-10-24T23:50:00+07:00");
        book(account, "C", "32000000", "SALARY", "2026-10-25T00:05:00+07:00");
        // Tiền cá nhân vào 8 ngày trước khi trừ phí: không phải "ngay trước"
        book(account, "C", "1000000", "TRANSFER_IN", "2026-09-07T09:00:00+07:00");
        book(account, "D", "500000", "PREMIUM", "2026-09-15T08:00:00+07:00");

        mvc.perform(behavior(account, "2026-10-24").with(jwt().authorities(new SimpleGrantedAuthority(BEHAVIOR_SCOPE))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountAgeDays").doesNotExist())
                .andExpect(jsonPath("$.salaryCredits3m").value(3))
                .andExpect(jsonPath("$.thirdPartyCreditBeforePremium").value(false));
    }

    /** HEAD: Spring trả lời bằng hàm xử lý GET, nên luật chỉ ghi GET sẽ để lọt nó xuống {@code authenticated()}. */
    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    void rejectsBehaviorRequestWithoutBehaviorScope(String method) throws Exception {
        String account = accountOpenedOn("2026-09-15");

        mvc.perform(behavior(method, account, "2026-10-24")).andExpect(status().isUnauthorized());
        mvc.perform(behavior(method, account, "2026-10-24")
                        .with(jwt().authorities(new SimpleGrantedAuthority(SUBMIT_SCOPE))))
                .andExpect(status().isForbidden());
    }

    @Test
    void reportsUnknownAccountAndMalformedInput() throws Exception {
        var scope = jwt().authorities(new SimpleGrantedAuthority(BEHAVIOR_SCOPE));

        mvc.perform(behavior("ACCTKN-IT-MISSING", "2026-10-24").with(scope))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
        mvc.perform(behavior("ACCTKN-IT-1", "24/10/2026").with(scope)).andExpect(status().isBadRequest());
        mvc.perform(get("/v1/accounts/ACCTKN-IT-1/behavior-features").with(scope))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Trạng thái chi theo claim: chưa có lệnh chi → items rỗng; đã chi → SUCCEEDED, không lộ tài khoản nhận")
    void listsDisbursementByClaimId() throws Exception {
        var scope = jwt().authorities(new SimpleGrantedAuthority(SUBMIT_SCOPE));
        String claimId = "CLM-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        mvc.perform(get("/v1/disbursements").param("claimId", claimId).with(scope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        String account = openAccount("0", "ACTIVE");
        disbursements.execute(ExecuteDisbursementCommand.ofApprovedClaim(
                UUID.randomUUID(), claimId, UUID.randomUUID(), account, Money.of("8000000", "VND"), "PARTIAL", 12));

        mvc.perform(get("/v1/disbursements").param("claimId", claimId).with(scope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].claimId").value(claimId))
                .andExpect(jsonPath("$.items[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.items[0].amount.amount").value("8000000.00"))
                .andExpect(jsonPath("$.items[0].bankReference").isNotEmpty())
                .andExpect(jsonPath("$.items[0].payoutAccountRef").doesNotExist());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    void rejectsDisbursementLookupWithoutClaimScope(String method) throws Exception {
        mvc.perform(request(HttpMethod.valueOf(method), "/v1/disbursements").param("claimId", "CLM-IT-1"))
                .andExpect(status().isUnauthorized());
        mvc.perform(request(HttpMethod.valueOf(method), "/v1/disbursements").param("claimId", "CLM-IT-1")
                        .with(jwt().authorities(new SimpleGrantedAuthority(BEHAVIOR_SCOPE))))
                .andExpect(status().isForbidden());
    }

    /** Luật tra cứu không ghi phương thức: đứng trước luật POST thì người nộp hồ sơ qua được cả lệnh chi. */
    @Test
    @DisplayName("Quyền tra cứu của người nộp không mở được POST /v1/disbursements")
    void doesNotLetLookupScopePostDisbursements() throws Exception {
        mvc.perform(post("/v1/disbursements").with(jwt().authorities(new SimpleGrantedAuthority(SUBMIT_SCOPE))))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectsDisbursementLookupWithBadClaimId() throws Exception {
        mvc.perform(get("/v1/disbursements").param("claimId", "clm lower")
                        .with(jwt().authorities(new SimpleGrantedAuthority("SCOPE_claims:approve"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_ID"));
    }

    private static MockHttpServletRequestBuilder behavior(String account, String asOf) {
        return behavior("GET", account, asOf);
    }

    private static MockHttpServletRequestBuilder behavior(String method, String account, String asOf) {
        return request(HttpMethod.valueOf(method), "/v1/accounts/" + account + "/behavior-features")
                .param("asOf", asOf);
    }

    private String accountOpenedOn(String openedOn) {
        String account = openAccount("0", "ACTIVE");
        jdbc.update("UPDATE mock_core_bank.account SET opened_on = ?::date WHERE account_ref = ?", openedOn, account);
        return account;
    }

    private void book(String account, String direction, String amount, String category, String bookedAt) {
        jdbc.update(
                """
                INSERT INTO mock_core_bank.ledger_entry
                    (account_id, direction, amount, balance_after, category, booked_at)
                SELECT id, ?, ?, 0, ?, ? FROM mock_core_bank.account WHERE account_ref = ?
                """,
                direction,
                new BigDecimal(amount),
                category,
                Timestamp.from(OffsetDateTime.parse(bookedAt).toInstant()),
                account);
    }
}
