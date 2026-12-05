/**
 * Hiện thực use case. Ranh giới transaction đặt ở đây bằng {@code TransactionOperations} (không annotation Spring, test
 * như Java thuần; tránh lỗi self-invocation của {@code @Transactional}).
 */
package com.insurbank.policy.application.service;
