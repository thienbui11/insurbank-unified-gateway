package com.insurbank.policy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Điểm khởi động Policy Service: hợp đồng, lịch kỳ phí, phát {@code PremiumDue}, nhận kết quả thu phí.
 */
@SpringBootApplication
public class PolicyApplication {

    public static void main(String[] args) {
        SpringApplication.run(PolicyApplication.class, args);
    }
}
