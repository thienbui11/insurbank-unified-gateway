package com.insurbank.policy.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase.Outcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Collection;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimSubmissionJobTest {

    private final ProcessClaimSubmissionsUseCase useCase = mock(ProcessClaimSubmissionsUseCase.class);
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final ClaimSubmissionJob job = new ClaimSubmissionJob(useCase, meters, 20);

    @Test
    @DisplayName("Mọi kết quả có mặt với giá trị 0 ngay khi khởi động")
    void shouldRegisterEveryOutcomeAtZero() {
        assertThat(counters()).hasSize(Outcome.values().length).allSatisfy(c -> assertThat(c.count()).isZero());
    }

    @Test
    @DisplayName("Một hồ sơ chờ OCR chỉ tăng đúng counter của kết quả đó")
    void shouldCountOutcomeOfEachClaim() {
        when(useCase.processNext()).thenReturn(Optional.of(Outcome.WAITING_FOR_OCR), Optional.empty());

        job.run();

        assertThat(counters())
                .filteredOn(c -> c.count() > 0)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.count()).isEqualTo(1);
                    assertThat(c.getId().getTag("outcome")).isEqualTo("WAITING_FOR_OCR");
                });
    }

    private Collection<Counter> counters() {
        return meters.find("policy.claim_submission.processed").counters();
    }
}
