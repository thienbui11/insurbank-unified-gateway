/**
 * Adapter chủ động theo lịch (driving adapter giống consumer Kafka): PaymentReconciliationJob gọi ReconcilePaymentsUseCase.
 * Không chứa logic nghiệp vụ, không mở transaction.
 */
package com.insurbank.payment.adapter.in.scheduling;
