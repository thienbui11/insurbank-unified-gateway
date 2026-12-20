package com.insurbank.policy.application.service;

import static com.insurbank.policy.application.service.FakeClaimServices.down;
import static com.insurbank.policy.application.service.FakeClaimServices.vnd;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.command.SubmitClaimCommand;
import com.insurbank.policy.application.port.in.SubmitClaimResult;
import com.insurbank.policy.application.port.in.SubmitRefusal;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SubmitClaimServiceTest {

    private static final UUID POLICY_ID = PolicyFixtures.POLICY_ID;
    private static final LocalDate EFFECTIVE = LocalDate.of(2026, 9, 20);
    private static final LocalDate EVENT = LocalDate.of(2026, 10, 24);

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final FakeClaimServices.Ocr ocr = new FakeClaimServices.Ocr();
    private final SubmitClaimService service = new SubmitClaimService(store, store, ocr,
            () -> UUID.fromString("0193a9e2-7c4d-7abc-9def-0123456789ab"),
            Clock.fixed(PolicyFixtures.NOW, ZoneOffset.UTC), ZoneId.of("Asia/Ho_Chi_Minh"), store);

    private void healthPolicy(PolicyStatus status, String rulesVersion) {
        store.with(PolicyFixtures.policy(status))
                .with(new PolicyCoverage(POLICY_ID, "HEALTH_GOLD", LineOfBusiness.HEALTH, vnd("200000000"), EFFECTIVE,
                        EFFECTIVE.plusYears(1)));
        if (rulesVersion != null) {
            store.rulesVersions.put(POLICY_ID, rulesVersion);
        }
    }

    private static SubmitClaimCommand command(String hash) {
        return new SubmitClaimCommand(POLICY_ID, Benefit.INPATIENT, EVENT, null, new byte[] {1, 2, 3}, "officer",
                new RequestKey("insurbank-web", "submit-key-0001", hash));
    }

    @Test
    void shouldStoreSubmissionWaitingForOcr() {
        healthPolicy(PolicyStatus.ACTIVE, "SK-2026.1");

        SubmitClaimResult result = service.submit(command("a".repeat(64)));

        assertThat(result).isInstanceOfSatisfying(SubmitClaimResult.Accepted.class, a -> {
            assertThat(a.replayed()).isFalse();
            assertThat(a.submission().claimId()).isEqualTo("CLM-2026-0123456789AB");
            assertThat(a.submission().status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
            assertThat(a.submission().ocrJobId()).isEqualTo(ocr.jobId);
            assertThat(a.submission().invoiceType()).isEqualTo(InvoiceType.HOSPITAL);
            assertThat(a.submission().submittedBy()).isEqualTo("officer");
        });
        assertThat(ocr.submitted).containsExactly(InvoiceType.HOSPITAL);
        assertThat(store.submissions).hasSize(1);
    }

    @Test
    void shouldReplaySameRequestWithoutCallingOcrAgain() {
        healthPolicy(PolicyStatus.ACTIVE, "SK-2026.1");
        service.submit(command("a".repeat(64)));

        SubmitClaimResult replay = service.submit(command("a".repeat(64)));
        SubmitClaimResult reused = service.submit(command("b".repeat(64)));

        assertThat(replay).isInstanceOfSatisfying(SubmitClaimResult.Accepted.class,
                a -> assertThat(a.replayed()).isTrue());
        assertThat(reused).isInstanceOf(SubmitClaimResult.KeyReused.class);
        assertThat(ocr.submitted).hasSize(1);
        assertThat(store.submissions).hasSize(1);
    }

    @Test
    void shouldRefuseBeforeCallingAi() {
        healthPolicy(PolicyStatus.LAPSED, "SK-2026.1");
        assertThat(service.submit(command("a".repeat(64))))
                .isEqualTo(new SubmitClaimResult.Refused(SubmitRefusal.POLICY_NOT_IN_FORCE));

        store.policies.clear();
        healthPolicy(PolicyStatus.ACTIVE, null);
        store.rulesVersions.clear();
        assertThat(service.submit(command("a".repeat(64))))
                .isEqualTo(new SubmitClaimResult.Refused(SubmitRefusal.PRODUCT_RULES_UNKNOWN));

        assertThat(ocr.submitted).isEmpty();
        assertThat(store.submissions).isEmpty();
    }

    @Test
    void shouldReportUnknownPolicy() {
        assertThat(service.submit(command("a".repeat(64))))
                .isEqualTo(new SubmitClaimResult.Refused(SubmitRefusal.POLICY_NOT_FOUND));
    }

    @Test
    void shouldStoreNothingWhenAiUnavailable() {
        healthPolicy(PolicyStatus.ACTIVE, "SK-2026.1");
        ocr.submitFailure = down("ai");

        assertThat(service.submit(command("a".repeat(64)))).isInstanceOf(SubmitClaimResult.Unavailable.class);
        assertThat(store.submissions).isEmpty();
    }

    @Test
    void shouldReportImageRejectedByAi() {
        healthPolicy(PolicyStatus.ACTIVE, "SK-2026.1");
        ocr.submitFailure = new InvoiceOcrPort.ImageRejectedException(415, "ocr-unsupported-media-type");

        assertThat(service.submit(command("a".repeat(64))))
                .isEqualTo(new SubmitClaimResult.ImageRejected(415, "ocr-unsupported-media-type"));
    }
}
