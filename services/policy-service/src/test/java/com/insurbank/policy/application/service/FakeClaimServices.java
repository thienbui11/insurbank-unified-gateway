package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.out.BehaviorFeaturesPort;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.AssessmentDecision;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.Money;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** AI Service và Payment Service giả cho unit test: trả lời theo kịch bản, ghi lại mọi lần gọi. */
final class FakeClaimServices {

    private FakeClaimServices() {}

    static Assessment assessment(
            AssessmentDecision decision, String claimed, String covered, String approved, Integer fraud) {
        return new Assessment(UUID.randomUUID(), decision, vnd(claimed), vnd(covered), vnd(approved), fraud,
                List.of("SK-4.3"), List.of(), "{\"decision\":\"" + decision + "\"}");
    }

    /** Hóa đơn {@code 0319000233 / 1C26TSM / 60862399} với kết quả tra cứu cho trước. */
    static InvoiceIdentity invoice(String lookupStatus) {
        return InvoiceIdentity.from("0319000233", "1C26TSM", "60862399", lookupStatus);
    }

    static Money vnd(String amount) {
        return amount == null ? null : Money.of(amount, "VND");
    }

    static ExternalServiceUnavailableException down(String service) {
        return new ExternalServiceUnavailableException(service, null, null);
    }

    static final class Ocr implements InvoiceOcrPort {
        final UUID jobId = UUID.randomUUID();
        final List<InvoiceType> submitted = new ArrayList<>();
        int stateCalls;
        /** Mặc định: đọc đủ định danh và cổng hóa đơn điện tử xác nhận khớp. */
        Supplier<OcrJobState> state = () -> new OcrJobState.Succeeded(invoice("VERIFIED"));
        RuntimeException submitFailure;
        Optional<OcrJobDocument> document = Optional.of(new OcrJobDocument("{\"status\":\"SUCCEEDED\"}", false));

        @Override
        public UUID submit(byte[] image, InvoiceType type) {
            if (submitFailure != null) {
                throw submitFailure;
            }
            submitted.add(type);
            return jobId;
        }

        @Override
        public OcrJobState state(UUID id) {
            stateCalls++;
            return state.get();
        }

        @Override
        public Optional<OcrJobDocument> document(UUID id) {
            return document;
        }
    }

    static final class Assessor implements ClaimAssessmentPort {
        final List<AssessRequest> requests = new ArrayList<>();
        final Deque<Supplier<AssessOutcome>> script = new ArrayDeque<>();
        Supplier<AssessOutcome> fallback;
        /** Chạy giữa lúc "AI đang thẩm định", VD để pod khác giành mất hạn giữ. */
        Runnable during = () -> {};

        Assessor answering(Assessment assessment) {
            fallback = () -> new AssessOutcome.Assessed(assessment);
            return this;
        }

        @Override
        public AssessOutcome assess(AssessRequest request) {
            requests.add(request);
            during.run();
            Supplier<AssessOutcome> next = script.isEmpty() ? fallback : script.poll();
            return next.get();
        }
    }

    static final class Behavior implements BehaviorFeaturesPort {
        final List<String> calls = new ArrayList<>();
        Supplier<Optional<BehaviorFeatures>> answer =
                () -> Optional.of(new BehaviorFeatures(400, 3, false));

        @Override
        public Optional<BehaviorFeatures> features(String accountRef, LocalDate asOf) {
            calls.add(accountRef + "@" + asOf);
            return answer.get();
        }
    }

    /** Ghi lại các lần chờ thay vì ngủ thật. */
    static final class RecordingSleeper implements ProcessClaimSubmissionsService.Sleeper {
        final List<Duration> pauses = new ArrayList<>();

        @Override
        public void sleep(Duration duration) {
            pauses.add(duration);
        }
    }
}
