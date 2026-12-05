package com.insurbank.policy.domain.exception;

import com.insurbank.policy.domain.model.PolicyStatus;
import java.util.UUID;

/** Chuyển trạng thái hợp đồng không hợp lệ (VD {@code LAPSED → ACTIVE} không qua thủ tục khôi phục). */
public class InvalidPolicyTransitionException extends RuntimeException {

    public InvalidPolicyTransitionException(UUID policyId, PolicyStatus from, PolicyStatus to) {
        super("Hợp đồng " + policyId + " không chuyển được từ " + from + " sang " + to);
    }
}
