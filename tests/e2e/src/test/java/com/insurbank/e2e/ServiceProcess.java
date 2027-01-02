package com.insurbank.e2e;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Một "pod": jar Spring Boot thật của service, chạy trong một tiến trình JVM riêng.
 *
 * <p>Chạy jar thay vì nạp class vào JVM của test vì hai service không chia sẻ code (ADR-0001): jar Spring Boot đã
 * repackage không dùng làm dependency được, và hai ứng dụng trong cùng JVM sẽ dùng chung classpath, chung
 * {@code static}. Tiến trình riêng cũng đúng với production hơn: pod chỉ thấy nhau qua Kafka và DB.
 */
final class ServiceProcess implements AutoCloseable {

    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final int PORT_RANGE_START = 20000;
    private static final int PORT_RANGE_END = 29999;
    private static final Set<Integer> ASSIGNED_PORTS = ConcurrentHashMap.newKeySet();

    private final String name;
    private final int port;
    private final Path logFile;
    private final Process process;

    private ServiceProcess(String name, int port, Path logFile, Process process) {
        this.name = name;
        this.port = port;
        this.logFile = logFile;
        this.process = process;
    }

    /** Khởi động jar với cổng HTTP trống; stdout và stderr ghi vào {@code <logDir>/<name>.log}. */
    static ServiceProcess start(String name, Path jar, List<String> args, Path logDir) throws IOException {
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Không thấy " + jar.toAbsolutePath().normalize()
                    + ". Build jar trước: make e2e, hoặc mvn -f services/<service>/pom.xml package -DskipTests");
        }
        Files.createDirectories(logDir);
        int port = freePort();
        Path logFile = logDir.resolve(name + ".log");
        List<String> command = new ArrayList<>(List.of(
                javaExecutable(),
                "-Xmx384m",
                "-XX:TieredStopAtLevel=1", // khởi động nhanh hơn; test ngắn nên không cần JIT tối ưu
                "-Dstdout.encoding=UTF-8", // log tiếng Việt đọc được khi stdout là file (Windows)
                "-jar",
                jar.toAbsolutePath().normalize().toString(),
                "--server.port=" + port,
                "--spring.output.ansi.enabled=never",
                "--logging.charset.console=UTF-8"));
        command.addAll(args);
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
        // Ctrl+C hoặc Maven dừng ngang: Ryuk dọn container, còn tiến trình service phải tự dọn ở đây
        Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
        return new ServiceProcess(name, port, logFile, process);
    }

    /** Chờ {@code /actuator/health/readiness} trả 200; tiến trình chết sớm thì báo lỗi kèm cuối log. */
    void awaitReady(Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (!process.isAlive()) {
                throw new IllegalStateException(
                        name + " dừng khi đang khởi động (exit " + process.exitValue() + ")\n" + tail(80));
            }
            if (isReady()) {
                return;
            }
            pause(Duration.ofMillis(500));
        }
        throw new IllegalStateException(name + " chưa sẵn sàng sau " + timeout + "\n" + tail(80));
    }

    String name() {
        return name;
    }

    Path logFile() {
        return logFile;
    }

    /** Địa chỉ HTTP của pod, để test gọi API thật (VD duyệt claim) như client ngoài. */
    URI baseUrl() {
        return URI.create("http://localhost:" + port);
    }

    /** {@code lines} dòng cuối của log, để in khi test thất bại. */
    String tail(int lines) {
        try {
            // Đọc thành byte rồi giải mã thay thế: một byte lỗi mã hóa không được làm mất cả đoạn log cần xem
            String[] all = new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8).split("\\R");
            int from = Math.max(0, all.length - lines);
            return "----- " + name + " (" + logFile + ") -----\n"
                    + String.join("\n", Arrays.asList(all).subList(from, all.length));
        } catch (IOException e) {
            return "----- " + name + ": không đọc được log " + logFile + ": " + e.getMessage();
        }
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    /** Gọi {@code /actuator/health/readiness} một lần, như probe của Kubernetes. */
    boolean isReady() {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/health/readiness"))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false; // chưa mở cổng
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** JVM đang chạy test (Maven dùng JAVA_HOME), để service chạy cùng phiên bản Java. */
    private static String javaExecutable() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    /**
     * Cổng HTTP cho một pod, chọn ngẫu nhiên trong {@link #PORT_RANGE_START}-{@link #PORT_RANGE_END}.
     *
     * <p>Không dùng {@code new ServerSocket(0)}: cổng đó nằm trong dải cổng động của hệ điều hành (Windows 49152-65535,
     * Linux 32768-60999), và từ lúc trả cổng tới lúc service bind (15-30 s khởi động Spring) thì kết nối ra ngoài của
     * chính các pod (JDBC, Kafka, Redis) có thể được cấp đúng cổng ấy: pod chết vì "Port ... already in use". Dải
     * 20000-29999 nằm ngoài dải động của cả hai hệ điều hành nên không kết nối nào tự nhận cổng ở đây; cổng đã cấp
     * được nhớ lại để hai pod không trùng nhau.
     */
    private static int freePort() throws IOException {
        for (int attempt = 0; attempt < 200; attempt++) {
            int port = ThreadLocalRandom.current().nextInt(PORT_RANGE_START, PORT_RANGE_END + 1);
            if (!ASSIGNED_PORTS.add(port)) {
                continue;
            }
            try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
                return socket.getLocalPort();
            } catch (IOException inUse) {
                // Có tiến trình khác đang giữ, hoặc cổng thuộc dải hệ điều hành dành riêng: thử cổng khác
            }
        }
        throw new IOException("Không tìm được cổng trống trong " + PORT_RANGE_START + "-" + PORT_RANGE_END);
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bị ngắt khi chờ service", e);
        }
    }
}
