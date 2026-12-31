package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.GetDisbursementQuery;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import java.util.List;
import org.springframework.transaction.support.TransactionOperations;

/** Tra mọi lần chi của một hồ sơ (ADR-0023). */
public class GetDisbursementService implements GetDisbursementQuery {

    private final DisbursementPersistencePort disbursements;
    private final TransactionOperations readTx;

    public GetDisbursementService(DisbursementPersistencePort disbursements, TransactionOperations readTx) {
        this.disbursements = disbursements;
        this.readTx = readTx;
    }

    @Override
    public List<DisbursementView> findByClaimId(String claimId) {
        return readTx.execute(s -> disbursements.findByClaimId(claimId).stream()
                .map(DisbursementView::of)
                .toList());
    }
}
