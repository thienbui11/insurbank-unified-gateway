package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.InvoiceType;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * OCR hóa đơn bất đồng bộ của AI Service ({@code POST /v1/ocr/invoices}, {@code GET /v1/ocr/jobs/{jobId}}). Gọi bằng
 * token dịch vụ của Policy, nên mọi job do Policy tạo thuộc cùng một chủ sở hữu bên AI.
 *
 * <p>Không bao giờ gọi trong transaction DB (bất biến 4). Lỗi tạm thời: {@link ExternalServiceUnavailableException}.
 */
public interface InvoiceOcrPort {

    /**
     * Nộp ảnh. AI trả lại job đang có nếu cùng ảnh, cùng loại chứng từ đã được nộp (chưa {@code FAILED}): gửi lại sau
     * khi pod chết không sinh job thừa.
     *
     * @throws ImageRejectedException AI từ chối ảnh (định dạng, kích thước, loại chứng từ)
     */
    UUID submit(byte[] image, InvoiceType type);

    OcrJobState state(UUID jobId);

    /**
     * Nguyên văn job (JSON của AI) cho trang web xem; Policy không lưu.
     *
     * @return rỗng nếu AI không còn job này
     */
    Optional<OcrJobDocument> document(UUID jobId);

    sealed interface OcrJobState {

        /** Chưa xong; hỏi lại sau {@code retryAfter}. */
        record Pending(Duration retryAfter) implements OcrJobState {
            public Pending {
                Objects.requireNonNull(retryAfter, "retryAfter");
            }
        }

        /** Đọc xong. Chỉ mang phần Policy cần để kiểm trùng hóa đơn; JSON OCR không được lưu ở Policy. */
        record Succeeded(InvoiceIdentity invoice) implements OcrJobState {
            public Succeeded {
                Objects.requireNonNull(invoice, "invoice");
            }
        }

        /** @param reason mã của AI, VD {@code EXTRACTION_UNPARSEABLE} */
        record Failed(String reason) implements OcrJobState {}

        /** AI không có job này (404): không chờ thêm được. */
        record Missing() implements OcrJobState {}
    }

    /** @param purged AI đã dọn nội dung (quá hạn lưu): {@code result} là {@code null} */
    record OcrJobDocument(String json, boolean purged) {}

    /** AI trả 4xx cho ảnh: lỗi của dữ liệu, gửi lại y hệt cũng vậy. */
    class ImageRejectedException extends RuntimeException {

        private final int status;
        private final String code;

        public ImageRejectedException(int status, String code) {
            super("AI từ chối ảnh: " + status + " " + code);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }
}
