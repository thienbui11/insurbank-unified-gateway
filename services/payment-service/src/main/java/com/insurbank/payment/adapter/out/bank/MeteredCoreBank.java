package com.insurbank.payment.adapter.out.bank;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.infrastructure.tracing.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Đo thời gian và kết quả mọi lời gọi ngân hàng: timer {@code payment.bank.calls{operation, outcome}}, và một thanh
 * {@code bank.<operation>} trên vết của giao dịch (ADR-0025). Bọc quanh adapter bất kỳ nên adapter ngân hàng thật cũng
 * được đo mà không phải sửa, và application không biết gì về số liệu.
 *
 * <p><b>Lỗi của chính việc đo bị nuốt</b> (chỉ ghi log). Ngân hàng có thể đã trừ tiền xong; {@code BankDebitStep} coi mọi
 * exception là {@code UNKNOWN}, nên để lỗi đo lọt ra ngoài sẽ biến một lần thu thành công thành "không rõ".
 *
 * <p>{@code outcome="unknown"} và {@code "error"} đều nghĩa là chưa biết tiền đã đi hay chưa: job đối soát sẽ hỏi lại ngân
 * hàng, không gửi lại lệnh (ADR-0007, ADR-0012).
 */
public final class MeteredCoreBank implements CoreBankPort {

    private static final Logger log = LoggerFactory.getLogger(MeteredCoreBank.class);

    /** Mốc của histogram, đủ để ước lượng p95/p99 từ một lệnh nhanh tới một lệnh hết timeout. */
    private static final Duration[] BUCKETS = {
        Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(10)
    };

    private enum Outcome {
        APPROVED, DECLINED, UNKNOWN, IN_PROGRESS, NOT_FOUND, ERROR
    }

    private enum Operation {
        DEBIT(Outcome.UNKNOWN, Outcome.APPROVED, Outcome.DECLINED, Outcome.UNKNOWN, Outcome.ERROR),
        CREDIT(Outcome.UNKNOWN, Outcome.APPROVED, Outcome.DECLINED, Outcome.UNKNOWN, Outcome.ERROR),
        INQUIRE(Outcome.ERROR, Outcome.APPROVED, Outcome.DECLINED, Outcome.IN_PROGRESS, Outcome.NOT_FOUND, Outcome.ERROR),
        INQUIRE_CREDIT(
                Outcome.ERROR, Outcome.APPROVED, Outcome.DECLINED, Outcome.IN_PROGRESS, Outcome.NOT_FOUND, Outcome.ERROR);

        /** Adapter trả {@code null}. */
        private final Outcome noAnswer;
        private final List<Outcome> outcomes;

        Operation(Outcome noAnswer, Outcome... outcomes) {
            this.noAnswer = noAnswer;
            this.outcomes = List.of(outcomes);
        }
    }

    private final CoreBankPort delegate;
    private final Traces traces;
    private final Map<Operation, Map<Outcome, Timer>> timers = new EnumMap<>(Operation.class);

    public MeteredCoreBank(CoreBankPort delegate, MeterRegistry meters, Traces traces) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.traces = Objects.requireNonNull(traces, "traces");
        // Tạo sẵn mọi tổ hợp: chuỗi xuất hiện muộn thì increase() bỏ sót lời gọi đầu tiên của nó
        for (Operation operation : Operation.values()) {
            Map<Outcome, Timer> byOutcome = new EnumMap<>(Outcome.class);
            for (Outcome outcome : operation.outcomes) {
                byOutcome.put(outcome, Timer.builder("payment.bank.calls")
                        .description("Thời gian và kết quả lời gọi ngân hàng")
                        .tag("operation", label(operation))
                        .tag("outcome", label(outcome))
                        .serviceLevelObjectives(BUCKETS)
                        .register(meters));
            }
            timers.put(operation, byOutcome);
        }
    }

    @Override
    public BankDebitOutcome debit(DebitInstruction instruction) {
        return measure(Operation.DEBIT, () -> delegate.debit(instruction), answer -> switch (answer) {
            case BankDebitOutcome.Approved a -> Outcome.APPROVED;
            case BankDebitOutcome.Declined d -> Outcome.DECLINED;
            case BankDebitOutcome.Unknown u -> Outcome.UNKNOWN;
        });
    }

    @Override
    public DebitInquiry inquire(UUID externalRef) {
        return measure(Operation.INQUIRE, () -> delegate.inquire(externalRef), answer -> switch (answer) {
            case DebitInquiry.Approved a -> Outcome.APPROVED;
            case DebitInquiry.Declined d -> Outcome.DECLINED;
            case DebitInquiry.InProgress p -> Outcome.IN_PROGRESS;
            case DebitInquiry.NotFound n -> Outcome.NOT_FOUND;
        });
    }

    @Override
    public BankCreditOutcome credit(CreditInstruction instruction) {
        return measure(Operation.CREDIT, () -> delegate.credit(instruction), answer -> switch (answer) {
            case BankCreditOutcome.Credited c -> Outcome.APPROVED;
            case BankCreditOutcome.Declined d -> Outcome.DECLINED;
            case BankCreditOutcome.Unknown u -> Outcome.UNKNOWN;
        });
    }

    @Override
    public CreditInquiry inquireCredit(UUID externalRef) {
        return measure(Operation.INQUIRE_CREDIT, () -> delegate.inquireCredit(externalRef), answer -> switch (answer) {
            case CreditInquiry.Credited c -> Outcome.APPROVED;
            case CreditInquiry.Declined d -> Outcome.DECLINED;
            case CreditInquiry.InProgress p -> Outcome.IN_PROGRESS;
            case CreditInquiry.NotFound n -> Outcome.NOT_FOUND;
        });
    }

    private <T> T measure(Operation operation, Supplier<T> call, Function<T, Outcome> classify) {
        long start = System.nanoTime();
        Outcome outcome = Outcome.ERROR; // giữ nguyên nếu lời gọi ném lỗi
        try {
            T answer = call.get();
            outcome = answer == null ? operation.noAnswer : classify.apply(answer);
            return answer;
        } finally {
            record(operation, outcome, System.nanoTime() - start);
        }
    }

    /** Hai việc tách nhau: số liệu hỏng thì vết vẫn có lời gọi này, và ngược lại. Không việc nào ném lỗi ra ngoài. */
    private void record(Operation operation, Outcome outcome, long nanos) {
        traces.finished("bank." + label(operation), Duration.ofNanos(nanos), Map.of("outcome", label(outcome)));
        try {
            timers.get(operation).get(outcome).record(nanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            log.warn("Không ghi được số liệu lời gọi ngân hàng {} ({}): {}", operation, outcome, e.toString());
        }
    }

    /** Cùng một cách viết cho nhãn số liệu và thẻ trên vết, để đối chiếu được hai bên. */
    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
