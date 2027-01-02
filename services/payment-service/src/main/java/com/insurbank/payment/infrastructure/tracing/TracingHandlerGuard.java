package com.insurbank.payment.infrastructure.tracing;

import io.micrometer.tracing.handler.TracingAwareMeterObservationHandler;
import io.micrometer.tracing.handler.TracingObservationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.util.ClassUtils;

/**
 * Giữ cho lỗi của thư viện lần vết không lọt ra ở những chỗ Spring tự gọi nó, không qua {@link Traces}: Kafka listener,
 * request HTTP, job hẹn giờ.
 *
 * <p>Kafka là chỗ đắt nhất. Spring Kafka mở span <b>trước</b> khối {@code try} của nó: lỗi ở đó làm mất message khỏi lô
 * đang xử lý, hoặc dừng hẳn consumer. Bọc ở đây thì mất một thanh trên vết, kỳ phí vẫn được thu.
 */
final class TracingHandlerGuard implements BeanPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(TracingHandlerGuard.class);

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        // Handler thứ hai ghi số liệu, nhưng cũng đọc span hiện tại từ thư viện lần vết
        if (bean instanceof TracingObservationHandler<?> || bean instanceof TracingAwareMeterObservationHandler<?>) {
            return guarded(bean);
        }
        return bean;
    }

    private static Object guarded(Object handler) {
        Class<?>[] types = ClassUtils.getAllInterfaces(handler);
        return Proxy.newProxyInstance(handler.getClass().getClassLoader(), types, (proxy, method, args) -> {
            try {
                return method.invoke(handler, args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                // Mọi bước của một handler đều trả void. Cùng hai loại lỗi với Traces.quietly
                if (method.getReturnType() == void.class
                        && (cause instanceof RuntimeException || cause instanceof LinkageError)) {
                    log.warn("Không ghi được vết, giao dịch không bị ảnh hưởng ({})", cause.getClass().getSimpleName());
                    return null;
                }
                throw cause;
            }
        });
    }
}
