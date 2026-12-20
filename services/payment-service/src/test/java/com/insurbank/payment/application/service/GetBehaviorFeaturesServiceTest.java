package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.port.out.AccountActivityPort;
import com.insurbank.payment.domain.model.AccountActivity;
import com.insurbank.payment.domain.model.BehaviorFeatures;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class GetBehaviorFeaturesServiceTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 10, 24);

    /** Port giả ghi lại khoảng ngày được hỏi. */
    private static final class RecordingPort implements AccountActivityPort {
        final List<String> calls = new ArrayList<>();
        Optional<AccountHistory> answer = Optional.empty();

        @Override
        public Optional<AccountHistory> findHistory(String accountRef, LocalDate from, LocalDate to) {
            calls.add(accountRef + " " + from + ".." + to);
            return answer;
        }
    }

    @Test
    void shouldAskBankOnlyForTheThreeMonthWindow() {
        RecordingPort port = new RecordingPort();
        port.answer = Optional.of(new AccountActivityPort.AccountHistory(
                LocalDate.of(2026, 9, 15),
                List.of(new AccountActivity(LocalDate.of(2026, 9, 18), AccountActivity.Kind.THIRD_PARTY_CREDIT),
                        new AccountActivity(LocalDate.of(2026, 9, 20), AccountActivity.Kind.PREMIUM_DEBIT))));

        Optional<BehaviorFeatures> features = new GetBehaviorFeaturesService(port).behaviorFeatures("ACCTKN-1", AS_OF);

        assertThat(port.calls).containsExactly("ACCTKN-1 2026-07-24..2026-10-24");
        assertThat(features).contains(new BehaviorFeatures(39, 0, true));
    }

    @Test
    void shouldReturnEmptyForUnknownAccount() {
        RecordingPort port = new RecordingPort();

        assertThat(new GetBehaviorFeaturesService(port).behaviorFeatures("ACCTKN-NONE", AS_OF)).isEmpty();
    }
}
