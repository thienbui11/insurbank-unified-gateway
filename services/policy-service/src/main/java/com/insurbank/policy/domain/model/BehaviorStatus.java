package com.insurbank.policy.domain.model;

/** Payment có trả đặc trưng hành vi tài khoản cho lần thẩm định không. Thiếu thì không tự duyệt (ca H5). */
public enum BehaviorStatus {
    PROVIDED,
    UNAVAILABLE
}
