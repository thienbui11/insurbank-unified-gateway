package com.insurbank.policy.domain.model;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Báo cáo thẩm định AI trả cho một hồ sơ, rút ra đúng các trường Java dùng để quyết định; {@code rawJson} là nguyên
 * văn báo cáo, lưu để kiểm toán ("Java đã dựa vào đề xuất nào"), domain không đọc.
 *
 * <p>Đây chỉ là đề xuất (ADR-0010): số chi cuối cùng vẫn do {@code ClaimDecisionCore} cắt theo hạn mức dưới khóa
 * {@code policy}.
 *
 * @param claimed tổng tiền trên hóa đơn; {@code null} khi AI không đọc chắc được tiền
 * @param covered phần thuộc phạm vi bảo hiểm sau loại trừ, trần, hạn mức: trần của người duyệt
 * @param approved số AI đề xuất chi; {@code null} khi AI tạm giữ (VD H5) hoặc không dùng được LLM
 * @param fraudScore {@code null} khi báo cáo không có phần gian lận
 * @param signals mã tín hiệu gian lận theo thứ tự báo cáo, chỉ để người duyệt đọc: không luật nào ở đây dựa vào nó. Là
 *     chuỗi chứ không phải enum, để tín hiệu mới của AI không làm hỏng việc đọc báo cáo
 */
public record Assessment(
        UUID assessmentId,
        AssessmentDecision decision,
        Money claimed,
        Money covered,
        Money approved,
        Integer fraudScore,
        List<String> citedClauses,
        List<String> signals,
        String rawJson) {

    public Assessment {
        Objects.requireNonNull(assessmentId, "assessmentId");
        Objects.requireNonNull(decision, "decision");
        citedClauses = List.copyOf(Objects.requireNonNull(citedClauses, "citedClauses"));
        signals = List.copyOf(Objects.requireNonNull(signals, "signals"));
        Objects.requireNonNull(rawJson, "rawJson");
        if (fraudScore != null && (fraudScore < 0 || fraudScore > 100)) {
            throw new IllegalArgumentException("Fraud Score ngoài 0-100: " + fraudScore);
        }
    }

    /**
     * Tự duyệt khi và chỉ khi đồng thời: AI đề xuất chi ({@code APPROVE}/{@code PARTIAL}), Fraud Score dưới 30 (kênh
     * AUTO), có số đề xuất dương không vượt số yêu cầu, có điều khoản trích dẫn, Payment đã trả đặc trưng hành vi, và
     * cổng hóa đơn điện tử xác nhận hóa đơn. Thiếu bất kỳ điều gì thì người duyệt quyết định: thiếu dữ liệu không bao
     * giờ được hiểu là "sạch".
     *
     * <p>Vì sao đòi hóa đơn {@code VERIFIED}: OCR đọc sai một chữ số là ra một hóa đơn khác và lọt qua kiểm trùng
     * (ADR-0017). AI chỉ cho 0 đến 25 điểm khi tra cứu không khớp, dưới ngưỡng 30 nên một mình điểm số không chặn được.
     */
    public AssessmentRoute route(BehaviorStatus behavior, InvoiceCheck invoice) {
        Objects.requireNonNull(behavior, "behavior");
        Objects.requireNonNull(invoice, "invoice");
        if (decision == AssessmentDecision.REJECT) {
            return AssessmentRoute.REJECT;
        }
        boolean autoApprovable = decision.proposesPayout()
                && behavior == BehaviorStatus.PROVIDED
                && invoice == InvoiceCheck.VERIFIED
                && fraudScore != null
                && ApprovalChannel.AUTO.permits(fraudScore)
                && hasPayableAmount(approved)
                && !citedClauses.isEmpty();
        return autoApprovable ? AssessmentRoute.AUTO_APPROVE : AssessmentRoute.REVIEW;
    }

    /**
     * Luật cho người duyệt bấm "Duyệt": số tiền = số nhập, không nhập thì lấy số AI đề xuất; phải dương và không vượt
     * {@code covered}. Người duyệt hạ được, không nâng quá trần code đã tính theo điều khoản. Fraud Score từ 60 không ai
     * duyệt.
     *
     * @param requested số người duyệt nhập, {@code null} = dùng số AI
     */
    public ReviewCheck checkReviewApproval(Money requested) {
        if (fraudScore != null && ApprovalChannel.requiresSiu(fraudScore)) {
            return new ReviewCheck.Refused(ReviewRefusal.SIU_REFERRAL);
        }
        if (fraudScore == null || claimed == null || covered == null || !covered.isPositive()
                || citedClauses.isEmpty()) {
            return new ReviewCheck.Refused(ReviewRefusal.NOT_APPROVABLE);
        }
        Money amount = requested != null ? requested : approved;
        if (amount == null) {
            return new ReviewCheck.Refused(ReviewRefusal.AMOUNT_REQUIRED);
        }
        if (!amount.sameCurrencyAs(covered) || !amount.sameCurrencyAs(claimed)) {
            return new ReviewCheck.Refused(ReviewRefusal.NOT_APPROVABLE);
        }
        if (!amount.isPositive()) {
            return new ReviewCheck.Refused(ReviewRefusal.AMOUNT_NOT_POSITIVE);
        }
        if (amount.isGreaterThan(covered) || amount.isGreaterThan(claimed)) {
            return new ReviewCheck.Refused(ReviewRefusal.AMOUNT_ABOVE_CAP);
        }
        return new ReviewCheck.Approvable(amount, decisionFor(amount));
    }

    /** Quyết định ghi vào {@code claim} khi tự duyệt: giữ nguyên đề xuất của AI. */
    public ClaimDecision autoDecision() {
        if (!decision.proposesPayout()) {
            throw new IllegalStateException("Đề xuất " + decision + " không có quyết định chi");
        }
        return ClaimDecision.valueOf(decision.name());
    }

    private ClaimDecision decisionFor(Money amount) {
        if (decision.proposesPayout() && amount.equals(approved)) {
            return autoDecision(); // người duyệt xác nhận đúng số AI: giữ quyết định của AI
        }
        return amount.equals(claimed) ? ClaimDecision.APPROVE : ClaimDecision.PARTIAL;
    }

    private boolean hasPayableAmount(Money amount) {
        return amount != null && claimed != null && amount.isPositive() && amount.sameCurrencyAs(claimed)
                && !amount.isGreaterThan(claimed);
    }
}
