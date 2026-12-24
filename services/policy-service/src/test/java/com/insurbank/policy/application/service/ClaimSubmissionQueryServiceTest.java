package com.insurbank.policy.application.service;

import static com.insurbank.policy.application.service.FakeClaimServices.assessment;
import static com.insurbank.policy.application.service.FakeClaimServices.invoice;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.port.in.GetClaimOcrQuery.Result;
import com.insurbank.policy.application.port.out.InvoiceOcrPort.OcrJobDocument;
import com.insurbank.policy.domain.model.AssessmentDecision;
import com.insurbank.policy.domain.model.BehaviorStatus;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.RequestKey;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimSubmissionQueryServiceTest {

    /** Mã claim của {@link ClaimFixtures#approvedOnOtherPolicy}: bên đang giữ hóa đơn. */
    private static final String WINNER = "CLM-2026-0000000BB66";
    private static final String LOSER = "CLM-2026-0000000AA55";

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final FakeClaimServices.Ocr ocr = new FakeClaimServices.Ocr();
    private final ClaimSubmissionQueryService service =
            new ClaimSubmissionQueryService(store, store, ocr);

    private ClaimSubmission submitted(String claimId) {
        UUID id = UUID.nameUUIDFromBytes(claimId.getBytes());
        ClaimSubmission s = ClaimSubmission.submit(id, claimId, PolicyFixtures.POLICY_ID, Benefit.INPATIENT,
                ClaimFixtures.EVENT_DATE, InvoiceType.HOSPITAL, null,
                new RequestKey("insurbank-web", "submit-" + claimId, "a".repeat(64)), "officer", UUID.randomUUID(),
                PolicyFixtures.NOW);
        store.submissions.put(id, s);
        return s;
    }

    private void assessed(String claimId, InvoiceIdentity invoice) {
        ClaimSubmission s = submitted(claimId).withInvoice(invoice).assessed(
                assessment(AssessmentDecision.APPROVE, "5000000", "5000000", "5000000", 0), BehaviorStatus.PROVIDED,
                PolicyFixtures.NOW);
        store.submissions.put(s.id(), s);
    }

    private String duplicateOf(String claimId) {
        return service.findByClaimId(claimId).orElseThrow().duplicateOfClaimId();
    }

    @Test
    @DisplayName("Hồ sơ đang giữ hóa đơn không bị báo trùng với chính nó")
    void shouldNotReportWinnerAsDuplicateOfItself() {
        assessed(WINNER, invoice("VERIFIED"));
        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(invoice("VERIFIED").fingerprint()));

        assertThat(duplicateOf(WINNER)).isNull();
    }

    @Test
    @DisplayName("Hồ sơ thua cuộc đua: AI không biết trùng, nhưng tra cứu vẫn nêu đúng claim đã dùng hóa đơn")
    void shouldReportWinnerOnLosingSubmission() {
        assessed(LOSER, invoice("VERIFIED"));
        assertThat(duplicateOf(LOSER)).as("chưa ai dùng hóa đơn").isNull();

        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(invoice("VERIFIED").fingerprint()));

        assertThat(duplicateOf(LOSER)).isEqualTo(WINNER);
    }

    @Test
    @DisplayName("Chưa OCR xong hoặc không đọc được số hóa đơn: không báo trùng với claim cũng không có hóa đơn")
    void shouldReportNothingBeforeOcrOrWithoutFingerprint() {
        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(null));
        submitted(LOSER);
        assertThat(duplicateOf(LOSER)).isNull();

        assessed(LOSER, InvoiceIdentity.from(null, null, null, "NOT_ELIGIBLE"));
        assertThat(duplicateOf(LOSER)).isNull();
    }

    @Test
    @DisplayName("AI không có job (404) khác với job đã dọn theo hạn lưu: không báo sai lý do cho người xem")
    void shouldTellMissingOcrJobFromPurgedOne() {
        submitted(LOSER);

        ocr.document = Optional.of(new OcrJobDocument("{\"status\":\"SUCCEEDED\"}", true));
        assertThat(service.ocr(LOSER)).isEqualTo(new Result.Purged());

        ocr.document = Optional.empty();
        assertThat(service.ocr(LOSER)).isEqualTo(new Result.Missing());
    }
}
