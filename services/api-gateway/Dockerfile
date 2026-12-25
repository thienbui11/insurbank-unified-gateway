# syntax=docker/dockerfile:1
# docker build -f services/api-gateway/Dockerfile -t insurbank/api-gateway .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY services/api-gateway/pom.xml services/api-gateway/pom.xml
COPY services/api-gateway/src services/api-gateway/src
# Không cần dependency:go-offline: cache mount đã giữ thư viện giữa các lần build, còn go-offline tải thêm nhiều thứ
# build không dùng
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -f services/api-gateway/pom.xml package -DskipTests \
 && java -Djarmode=tools -jar services/api-gateway/target/api-gateway-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER app
EXPOSE 8080 8084
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
