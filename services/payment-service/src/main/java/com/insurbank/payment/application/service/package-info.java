/**
 * ExecuteAutoDebitService: Redis lock → TX1 (inbox + payment) → gọi ngân hàng → TX2 (ADR-0006, 0007). Ranh giới
 * transaction đặt ở đây.
 */
package com.insurbank.payment.application.service;
