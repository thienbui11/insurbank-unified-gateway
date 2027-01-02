/**
 * Lần vết một giao dịch qua nhiều service (ADR-0025): bộ lấy mẫu, bộ lọc thẻ trước khi gửi, và {@code Traces} là lớp duy
 * nhất mà code khác được gọi. Lỗi ở gói này không bao giờ lọt vào luồng tiền.
 *
 * <p>Policy và Payment mỗi bên giữ một bản: hai service không chia sẻ code. Sửa bên này thì sửa bên kia.
 */
package com.insurbank.payment.infrastructure.tracing;
