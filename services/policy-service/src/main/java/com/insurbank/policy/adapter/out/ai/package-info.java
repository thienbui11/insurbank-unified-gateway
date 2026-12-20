/**
 * Client của AI Intelligent Service (OCR hóa đơn, thẩm định bồi thường) và bộ đọc JSON báo cáo thẩm định.
 *
 * <p>Gọi bằng {@code RestClient} với token client-credentials của Policy, timeout theo từng endpoint và circuit breaker
 * Resilience4j. Lỗi mạng, 5xx, 429, 401/403 (token) và mạch đang mở đều thành
 * {@code ExternalServiceUnavailableException}: job hẹn thử lại, request web trả 503.
 */
package com.insurbank.policy.adapter.out.ai;
