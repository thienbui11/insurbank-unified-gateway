package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.GetBehaviorFeaturesQuery;
import com.insurbank.payment.application.port.out.AccountActivityPort;
import com.insurbank.payment.domain.model.BehaviorFeatures;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Hỏi ngân hàng đúng cửa sổ 3 tháng rồi để domain tính ba đặc trưng. Không mở transaction: dữ liệu nằm ở core banking
 * (production là HTTP), không ở {@code payment_db}.
 */
public class GetBehaviorFeaturesService implements GetBehaviorFeaturesQuery {

    private final AccountActivityPort accountActivity;

    public GetBehaviorFeaturesService(AccountActivityPort accountActivity) {
        this.accountActivity = accountActivity;
    }

    @Override
    public Optional<BehaviorFeatures> behaviorFeatures(String accountRef, LocalDate asOf) {
        return accountActivity
                .findHistory(accountRef, BehaviorFeatures.windowStart(asOf), asOf)
                .map(history -> BehaviorFeatures.from(asOf, history.openedOn(), history.activities()));
    }
}
