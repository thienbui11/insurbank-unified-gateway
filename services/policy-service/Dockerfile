# syntax=docker/dockerfile:1
# Build từ THƯ MỤC GỐC repo (cần contracts/events):
#   docker build -f services/policy-service/Dockerfile -t insurbank/policy-service .

# ---------- Stage 1: build ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY contracts/events contracts/events
COPY services/policy-service/pom.xml services/policy-service/pom.xml
COPY services/policy-service/src services/policy-service/src
# Không cần dependency:go-offline: cache mount đã giữ thư viện giữa các lần build, còn go-offline tải thêm nhiều thứ
# build không dùng
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -f services/policy-service/pom.xml package -DskipTests \
 && java -Djarmode=tools -jar services/policy-service/target/policy-service-*.jar extract --layers --launcher --destination /extracted

# ---------- Stage 2: runtime ----------
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
# Ghi bằng số: Kubernetes không kiểm được một tên có phải root không, nên từ chối chạy (runAsNonRoot)
USER 10001
EXPOSE 8081
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
