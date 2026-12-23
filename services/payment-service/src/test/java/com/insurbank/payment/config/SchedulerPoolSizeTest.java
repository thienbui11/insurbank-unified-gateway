package com.insurbank.payment.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;

/** Thêm job mà quên tăng pool thì một job chậm lại có thể giữ chân {@code OutboxRelay}: báo ngay ở unit test. */
class SchedulerPoolSizeTest {

    @Test
    @DisplayName("spring.task.scheduling.pool.size đủ cho mỗi @Scheduled một luồng")
    void shouldHaveOneThreadPerScheduledJob() {
        List<String> jobs = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("com.insurbank.payment")
                .stream()
                .flatMap(type -> type.getMethods().stream())
                .filter(method -> method.isAnnotatedWith(Scheduled.class))
                .map(JavaMethod::getFullName)
                .toList();

        assertThat(jobs).isNotEmpty();
        assertThat(applicationYaml().get("spring.task.scheduling.pool.size"))
                .as("số luồng cho các job %s", jobs)
                .isInstanceOfSatisfying(Integer.class, size -> assertThat(size).isGreaterThanOrEqualTo(jobs.size()));
    }

    private static Properties applicationYaml() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return yaml.getObject();
    }
}
