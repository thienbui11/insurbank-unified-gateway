/**
 * ExecuteAutoDebitService: Redis lock → TX1 (inbox + payment) → gọi ngân hàng → TX2 (ADR-0006, 0007).
 * ReconcilePaymentsService: hỏi ngân hàng cho payment PROCESSING/UNKNOWN treo, chốt bằng optimistic lock (ADR-0012).
 * Ranh giới transaction đặt ở đây.
 */
package com.insurbank.payment.application.service;
