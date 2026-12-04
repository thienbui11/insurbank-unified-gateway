package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.GetPaymentQuery;
import com.insurbank.payment.application.port.in.PaymentView;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionOperations;

/** Tra cứu payment trong transaction chỉ đọc. */
public class GetPaymentService implements GetPaymentQuery {

    private final PaymentPersistencePort payments;
    private final TransactionOperations readTx;

    public GetPaymentService(PaymentPersistencePort payments, TransactionOperations readTx) {
        this.payments = payments;
        this.readTx = readTx;
    }

    @Override
    public Optional<PaymentView> findById(UUID paymentId) {
        Optional<PaymentView> view = readTx.execute(s -> payments.findById(paymentId).map(PaymentView::of));
        return view == null ? Optional.empty() : view;
    }
}
