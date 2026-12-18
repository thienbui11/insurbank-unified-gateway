package com.insurbank.policy.domain.model;

/** Cách tính hạn mức năm của một quyền lợi ({@code product_benefit_limit.limit_basis}, CHECK ở V5). */
public enum LimitBasis {
    /** Số cố định theo sản phẩm, VD nội trú SK-2026.1: 100.000.000/năm (SK-4.1). */
    FIXED,
    /** Bằng số tiền bảo hiểm của hợp đồng, VD bảo hiểm vật chất xe. */
    SUM_INSURED,
    /** Không có hạn mức năm, chỉ có trần theo lần do AI áp (VD ngoại trú SK-4.3). */
    NONE
}
