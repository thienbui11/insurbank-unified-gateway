package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ApprovalChannelTest {

    @Test
    @DisplayName("Tự duyệt chỉ khi Fraud Score < 30 (ngưỡng MANUAL_REVIEW của AI)")
    void shouldLetAutoChannelApproveOnlyBelowManualReviewThreshold() {
        assertThat(ApprovalChannel.AUTO.permits(0)).isTrue();
        assertThat(ApprovalChannel.AUTO.permits(29)).isTrue();
        assertThat(ApprovalChannel.AUTO.permits(30)).isFalse();
    }

    @Test
    @DisplayName("Người duyệt được duyệt tới 59; từ 60 (SIU) không kênh nào duyệt được")
    void shouldLetManualChannelApproveBelowSiuThreshold() {
        assertThat(ApprovalChannel.MANUAL.permits(30)).isTrue();
        assertThat(ApprovalChannel.MANUAL.permits(59)).isTrue();
        assertThat(ApprovalChannel.MANUAL.permits(60)).isFalse();
        assertThat(ApprovalChannel.requiresSiu(60)).isTrue();
        assertThat(ApprovalChannel.requiresSiu(59)).isFalse();
    }

    @Test
    void shouldRejectFraudScoreOutsideZeroToHundred() {
        assertThatThrownBy(() -> ApprovalChannel.MANUAL.permits(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApprovalChannel.MANUAL.permits(101)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Tự duyệt ghi approvedBy = system:auto như hợp đồng ClaimApproved; người duyệt ghi id của họ")
    void shouldNameApprover() {
        assertThat(ApprovalChannel.AUTO.approvedBy("svc-claim-api")).isEqualTo("system:auto");
        assertThat(ApprovalChannel.MANUAL.approvedBy("u-reviewer-07")).isEqualTo("u-reviewer-07");
    }
}
