package com.insurbank.payment.application.port.in;

import com.insurbank.payment.domain.model.BehaviorFeatures;
import java.time.LocalDate;
import java.util.Optional;

/** Đặc trưng hành vi tài khoản cho thẩm định bồi thường (Policy Service gọi, ca H5). Chỉ đọc. */
public interface GetBehaviorFeaturesQuery {

    /** @return rỗng nếu ngân hàng không có tài khoản này */
    Optional<BehaviorFeatures> behaviorFeatures(String accountRef, LocalDate asOf);
}
