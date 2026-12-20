package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.ClaimIntake;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyTransition;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PolicyPersistencePort {

    /** Mốc bắt đầu cho phân trang theo id. */
    UUID FIRST_PAGE = new UUID(0L, 0L);

    /**
     * Đọc và khóa dòng hợp đồng ({@code SELECT ... FOR UPDATE}) tới hết transaction.
     *
     * <p>Mọi thay đổi trạng thái hợp đồng (kết quả thu phí, job mất hiệu lực, sau này là trừ hạn mức bồi thường) đều
     * khóa dòng này trước, nên các quyết định về một hợp đồng diễn ra tuần tự, mỗi quyết định thấy đủ kỳ nợ mới nhất.
     */
    Optional<Policy> lockById(UUID policyId);

    /**
     * Sản phẩm, nghiệp vụ, số tiền bảo hiểm và thời hạn của hợp đồng, cho duyệt bồi thường. Gọi sau {@link #lockById}
     * trong cùng transaction; các cột này không đổi khi thu phí nên đọc thường, không khóa thêm.
     */
    Optional<PolicyCoverage> findCoverage(UUID policyId);

    /**
     * Thời hạn, sản phẩm, trạng thái, token tài khoản và {@code product.rules_version} để nhận và thẩm định hồ sơ nộp
     * qua web. Đọc thường, không khóa: chỉ dùng kiểm sớm và dựng yêu cầu thẩm định; quyết định tiền vẫn khóa lại.
     */
    Optional<ClaimIntake> findClaimIntake(UUID policyId);

    /**
     * Lưu trạng thái mới và ghi {@code policy_status_history} trong transaction hiện tại.
     *
     * @return hợp đồng sau khi lưu (version mới)
     * <p>Dòng đã bị đổi kể từ lúc đọc (version khác) thì hiện thực ném lỗi xung đột optimistic lock; transaction
     * rollback và lần giao lại / lần chạy sau đọc lại dữ liệu mới.
     */
    Policy apply(PolicyTransition transition);

    /**
     * Id hợp đồng {@code GRACE} có kỳ nợ đã quá ân hạn tính tới ngày {@code today}, theo id tăng dần sau {@code after}.
     * Chỉ là bộ lọc thô để job không phải nạp mọi hợp đồng; quyết định cuối cùng vẫn làm trong domain sau khi khóa.
     */
    List<UUID> findGracePoliciesPastGrace(LocalDate today, UUID after, int limit);
}
