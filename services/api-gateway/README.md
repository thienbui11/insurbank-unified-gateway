# API Gateway

Spring Cloud Gateway (WebFlux). Routes `/policy/**` → 8081, `/payment/**` → 8082 and `/ai/**` → 8083; validates JWTs (OAuth2 resource server); rate-limits payment routes with Redis. Correlation id propagation and the detailed security policy come in week 4.

```bash
mvn -B verify
mvn spring-boot:run
```
