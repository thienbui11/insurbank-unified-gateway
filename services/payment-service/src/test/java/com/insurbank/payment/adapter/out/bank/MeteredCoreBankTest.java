package com.insurbank.payment.adapter.out.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInquiry;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInquiry;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.infrastructure.tracing.TracingHarness;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class MeteredCoreBankTest {

    private static final UUID REF = UUID.fromString("0192f0c1-2d3e-7000-8000-000000000001");
    private static final Instant EXPIRES_AT = Instant.parse("2026-12-24T08:00:30Z");
    private static final DebitInstruction DEBIT =
            new DebitInstruction(REF, "ACCTKN-UT", Money.of("500000", "VND"), EXPIRES_AT);
    private static final CreditInstruction CREDIT =
            new CreditInstruction(REF, "ACCTKN-UT", Money.of("500000", "VND"), EXPIRES_AT);

    private final CoreBankPort delegate = mock(CoreBankPort.class);
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final TracingHarness tracing = new TracingHarness();
    private final MeteredCoreBank bank = new MeteredCoreBank(delegate, meters, tracing.traces);

    /** Bốn lệnh của {@link CoreBankPort}, để một khẳng định chạy cho cả bốn. */
    enum Operation {
        DEBIT_MONEY("debit", b -> b.debit(DEBIT)),
        CREDIT_MONEY("credit", b -> b.credit(CREDIT)),
        INQUIRE("inquire", b -> b.inquire(REF)),
        INQUIRE_CREDIT("inquire_credit", b -> b.inquireCredit(REF));

        final String tag;
        final Function<CoreBankPort, Object> call;

        Operation(String tag, Function<CoreBankPort, Object> call) {
            this.tag = tag;
            this.call = call;
        }
    }

    static Stream<Arguments> answers() {
        return Stream.of(
                arguments(Operation.DEBIT_MONEY, new BankDebitOutcome.Approved("MCB-1"), "approved"),
                arguments(Operation.DEBIT_MONEY, new BankDebitOutcome.Declined("X", "x", true), "declined"),
                arguments(Operation.DEBIT_MONEY, new BankDebitOutcome.Unknown("x"), "unknown"),
                arguments(Operation.CREDIT_MONEY, new BankCreditOutcome.Credited("MCB-1"), "approved"),
                arguments(Operation.CREDIT_MONEY, new BankCreditOutcome.Declined("X", "x"), "declined"),
                arguments(Operation.CREDIT_MONEY, new BankCreditOutcome.Unknown("x"), "unknown"),
                arguments(Operation.INQUIRE, new DebitInquiry.Approved("MCB-1"), "approved"),
                arguments(Operation.INQUIRE, new DebitInquiry.Declined("X", "x", false), "declined"),
                arguments(Operation.INQUIRE, new DebitInquiry.InProgress(), "in_progress"),
                arguments(Operation.INQUIRE, new DebitInquiry.NotFound(), "not_found"),
                arguments(Operation.INQUIRE_CREDIT, new CreditInquiry.Credited("MCB-1"), "approved"),
                arguments(Operation.INQUIRE_CREDIT, new CreditInquiry.Declined("X", "x"), "declined"),
                arguments(Operation.INQUIRE_CREDIT, new CreditInquiry.InProgress(), "in_progress"),
                arguments(Operation.INQUIRE_CREDIT, new CreditInquiry.NotFound(), "not_found"));
    }

    @ParameterizedTest(name = "{0} → {2}")
    @MethodSource("answers")
    @DisplayName("Trả nguyên câu trả lời của ngân hàng và đếm đúng một nhãn")
    void shouldReturnSameOutcomeAndCountIt(Operation operation, Object answer, String outcome) {
        when(operation.call.apply(delegate)).thenReturn(answer);

        assertThat(operation.call.apply(bank)).isSameAs(answer);

        assertThat(called()).containsExactly(Tags.of("operation", operation.tag, "outcome", outcome));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("Ngân hàng lỗi: ném nguyên lỗi đó, đếm vào error")
    void shouldRethrowSameExceptionAndCountError(Operation operation) {
        RuntimeException timeout = new IllegalStateException("timeout");
        when(operation.call.apply(delegate)).thenThrow(timeout);

        assertThat(catchThrowable(() -> operation.call.apply(bank))).isSameAs(timeout);

        assertThat(called()).containsExactly(Tags.of("operation", operation.tag, "outcome", "error"));
    }

    @Test
    @DisplayName("Ngân hàng đã trừ tiền, ghi số liệu lỗi: vẫn là Approved, không thành UNKNOWN")
    void shouldKeepApprovedResultWhenRecordingFails() {
        BankDebitOutcome approved = new BankDebitOutcome.Approved("MCB-1");
        when(delegate.debit(DEBIT)).thenReturn(approved);

        MeteredCoreBank broken = new MeteredCoreBank(delegate, new BrokenRegistry(), tracing.traces);

        assertThat(tracing.inRecordedTrace(() -> broken.debit(DEBIT))).isSameAs(approved);
        assertThat(tracing.spans.named("bank.debit")).as("số liệu hỏng không làm mất thanh trên vết").hasSize(1);
    }

    @Test
    @DisplayName("Ngân hàng đã trừ tiền, lần vết hỏng: vẫn là Approved, số liệu vẫn được ghi")
    void shouldKeepApprovedResultWhenTracingIsBroken() {
        BankDebitOutcome approved = new BankDebitOutcome.Approved("MCB-1");
        when(delegate.debit(DEBIT)).thenReturn(approved);

        assertThat(new MeteredCoreBank(delegate, meters, TracingHarness.broken()).debit(DEBIT)).isSameAs(approved);
        assertThat(called()).containsExactly(Tags.of("operation", "debit", "outcome", "approved"));
    }

    @Test
    @DisplayName("Ngân hàng lỗi và lần vết cũng hỏng: người gọi thấy lỗi của ngân hàng")
    void shouldKeepOriginalExceptionWhenTracingIsBroken() {
        RuntimeException timeout = new IllegalStateException("timeout");
        when(delegate.debit(DEBIT)).thenThrow(timeout);
        MeteredCoreBank broken = new MeteredCoreBank(delegate, meters, TracingHarness.broken());

        assertThat(catchThrowable(() -> broken.debit(DEBIT))).isSameAs(timeout);
    }

    @ParameterizedTest(name = "{0} → {2}")
    @MethodSource("answers")
    @DisplayName("Trong một vết: lời gọi ngân hàng là một thanh, chỉ kèm kết quả")
    void shouldRecordBankCallAsSpanOfCurrentTrace(Operation operation, Object answer, String outcome) {
        when(operation.call.apply(delegate)).thenReturn(answer);

        tracing.inRecordedTrace(() -> operation.call.apply(bank));

        SpanData request = tracing.spans.named("request").getFirst();
        assertThat(tracing.spans.named("bank." + operation.tag)).singleElement().satisfies(span -> {
            assertThat(span.getParentSpanId()).isEqualTo(request.getSpanId());
            assertThat(span.getEndEpochNanos()).isGreaterThan(span.getStartEpochNanos());
            assertThat(span.getAttributes()).isEqualTo(Attributes.of(AttributeKey.stringKey("outcome"), outcome));
        });
    }

    @Test
    @DisplayName("Ngoài mọi vết (job đối soát): không có thanh nào")
    void shouldNotRecordSpanOutsideATrace() {
        bank.inquire(REF);
        tracing.inUnrecordedSpan(() -> bank.inquire(REF));

        assertThat(tracing.spans.all()).isEmpty();
    }

    @Test
    @DisplayName("Ngân hàng lỗi và ghi số liệu cũng lỗi: người gọi thấy lỗi của ngân hàng")
    void shouldKeepOriginalExceptionWhenRecordingFails() {
        RuntimeException timeout = new IllegalStateException("timeout");
        when(delegate.debit(DEBIT)).thenThrow(timeout);
        MeteredCoreBank broken = new MeteredCoreBank(delegate, new BrokenRegistry(), tracing.traces);

        assertThat(catchThrowable(() -> broken.debit(DEBIT))).isSameAs(timeout);
    }

    @Test
    @DisplayName("Adapter trả null: chuyển nguyên null cho use case xử lý, đếm là unknown")
    void shouldPassNullThroughAsUnknown() {
        assertThat(bank.debit(DEBIT)).isNull();

        assertThat(called()).containsExactly(Tags.of("operation", "debit", "outcome", "unknown"));
    }

    @Test
    @DisplayName("Mọi kết quả có mặt với giá trị 0 ngay khi khởi động")
    void shouldRegisterEveryOutcomeAtZero() {
        assertThat(timers()).hasSize(18).allSatisfy(timer -> assertThat(timer.count()).isZero());
    }

    static Stream<Operation> operations() {
        return Stream.of(Operation.values());
    }

    private Collection<Timer> timers() {
        return meters.find("payment.bank.calls").timers();
    }

    /** Nhãn của từng timer đã ghi, lặp lại theo số lần ghi. */
    private Stream<Tags> called() {
        return timers().stream()
                .flatMap(timer -> Stream.generate(() -> Tags.of(timer.getId().getTags())).limit(timer.count()));
    }

    /** Registry có timer luôn lỗi khi ghi. */
    private static final class BrokenRegistry extends SimpleMeterRegistry {

        @Override
        protected Timer newTimer(Meter.Id id, DistributionStatisticConfig config, PauseDetector pauseDetector) {
            Timer timer = mock(Timer.class);
            doThrow(new IllegalStateException("registry")).when(timer).record(anyLong(), any());
            return timer;
        }
    }
}
