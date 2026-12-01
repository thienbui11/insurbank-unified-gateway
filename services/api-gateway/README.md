# API Gateway

Spring Cloud Gateway (WebFlux). Định tuyến `/policy/**` → 8081, `/payment/**` → 8082, `/ai/**` → 8083; xác thực JWT (OAuth2 resource server); rate limit bằng Redis cho route thanh toán. Correlation id và chính sách bảo mật chi tiết thêm ở Tuần 4.

```bash
mvn -B verify
mvn spring-boot:run
```
