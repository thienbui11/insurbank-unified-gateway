package com.insurbank.policy.domain.model;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Claim mẫu cho unit test (ca E2 của {@code golden_cases.json}). Giá trị hư cấu. */
public final class ClaimFixtures {

    public static final UUID CLAIM_ROW_ID = UUID.fromString("0193f000-0000-7000-8000-000000000901");
    public static final String CLAIM_ID = "CLM-2026-1302";
    public static final LocalDate EVENT_DATE = LocalDate.of(2026, 11, 2);
    public static final PolicyPeriod POLICY_YEAR =
            new PolicyPeriod(LocalDate.of(2026, 3, 1), LocalDate.of(2027, 3, 1));
    public static final RequestKey REQUEST_KEY = new RequestKey("claim-api", "idem-key-0001", "a".repeat(64));

    private ClaimFixtures() {}

    public static Money vnd(String amount) {
        return Money.of(amount, "VND");
    }

    /** E2: đề xuất 15 triệu, còn 8 triệu → PARTIAL 8 triệu, hạn mức còn 0. */
    public static Claim partialE2() {
        ClaimAdjudication adjudication =
                ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd("15000000"), Optional.of(vnd("8000000")));
        return new Claim(CLAIM_ROW_ID, CLAIM_ID, PolicyFixtures.POLICY_ID, Benefit.INPATIENT, EVENT_DATE, REQUEST_KEY,
                vnd("15000000"), vnd("15000000"), adjudication, new LimitCharge(POLICY_YEAR.start(), vnd("0")),
                List.of("SK-4.1"), 0, null, null, "system:auto", PolicyFixtures.NOW);
    }

    /** Claim đã duyệt của một hợp đồng khác, dùng cùng hóa đơn: bên thắng trong các test chi trùng. */
    public static Claim approvedOnOtherPolicy(InvoiceFingerprint invoice) {
        return new Claim(UUID.fromString("0193f000-0000-7000-8000-000000000b66"), "CLM-2026-0000000BB66",
                UUID.fromString("0193f000-0000-7000-8000-000000000b01"), Benefit.OUTPATIENT, EVENT_DATE,
                new RequestKey("claim-api", "idem-key-bb66", "b".repeat(64)), vnd("5000000"), vnd("5000000"),
                ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd("5000000"), Optional.empty()), null,
                List.of("SK-4.3"), 0, null, invoice, "system:auto", PolicyFixtures.NOW);
    }
}
