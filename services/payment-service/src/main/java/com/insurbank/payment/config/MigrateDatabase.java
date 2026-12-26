package com.insurbank.payment.config;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * Chạy migration rồi thoát, dùng cho bước migration của lần triển khai (ADR-0021). Đọc cùng {@code application.yml} và
 * cùng image với service, nên không có bản cấu hình Flyway thứ hai để lệch nhau. Profile {@code local} thêm sổ cái ngân hàng giả lập, như trong cụm k3d.
 *
 * <p>Tách khỏi lúc khởi động vì migration hỏng phải dừng lần triển khai trước khi pod nào bị thay, và migration lâu không
 * được làm pod quá hạn {@code startupProbe}. Chạy ở máy và trong test thì service vẫn tự migrate như cũ.
 *
 * <p>Cố ý không gắn {@code @Configuration}: component scan của service sẽ nạp nhầm lớp này.
 */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class MigrateDatabase {

    public static void main(String[] args) {
        new SpringApplicationBuilder(MigrateDatabase.class)
                .web(WebApplicationType.NONE)
                .run(args)
                .close();
    }
}
