package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.GetDisbursementQuery;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.domain.model.Disbursement;
import java.util.Optional;
import org.springframework.transaction.support.TransactionOperations;

/** Mỗi claim có tối đa một lệnh chi (khóa {@code claim:{claimId}}), nên tra theo khóa idempotency. */
public class GetDisbursementService implements GetDisbursementQuery {

    private final DisbursementPersistencePort disbursements;
    private final TransactionOperations readTx;

    public GetDisbursementService(DisbursementPersistencePort disbursements, TransactionOperations readTx) {
        this.disbursements = disbursements;
        this.readTx = readTx;
    }

    @Override
    public Optional<DisbursementView> findByClaimId(String claimId) {
        Optional<DisbursementView> view = readTx.execute(s -> disbursements
                .findByIdempotencyKey(Disbursement.idempotencyKeyOf(claimId))
                .map(DisbursementView::of));
        return view == null ? Optional.empty() : view;
    }
}
