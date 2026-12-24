package com.insurbank.payment.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.Yaml;

/**
 * Đọc tên số liệu và giá trị nhãn mà rule cảnh báo và dashboard Grafana đang dùng ({@code infra/observability}).
 *
 * <p>Payment và Policy không chia sẻ code (ADR-0001) nên mỗi service giữ một bản của lớp này.
 */
public final class MonitoringFiles {

    private static final Path ROOT = Path.of("..", "..", "infra", "observability");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:]*");
    /** Nội dung trong dấu nháy là giá trị nhãn, không phải tên số liệu. */
    private static final Pattern QUOTED = Pattern.compile("\"[^\"]*\"");

    private static final Pattern SELECTOR = Pattern.compile("(" + IDENTIFIER.pattern() + ")\\{([^}]*)}");
    /** Chỉ so sánh bằng. {@code =~}, {@code !=} không khẳng định một giá trị cụ thể phải tồn tại. */
    private static final Pattern LABEL_EQUALS = Pattern.compile("(" + IDENTIFIER.pattern() + ")\\s*=\\s*\"([^\"]*)\"");
    /** Nhãn do Prometheus gắn khi scrape, service không biết. */
    private static final Set<String> SCRAPE_LABELS = Set.of("job", "instance");

    private MonitoringFiles() {}

    /** Một điều kiện {@code metric{label="value"}} trong rule hoặc dashboard. */
    public record LabelMatcher(String metric, String label, String value) {}

    /** Mọi tên bắt đầu bằng một trong các tiền tố, lấy từ {@code expr} của rule và dashboard. */
    public static SortedSet<String> metricNames(String... prefixes) {
        SortedSet<String> names = new TreeSet<>();
        for (String expression : expressions()) {
            Matcher identifiers = IDENTIFIER.matcher(QUOTED.matcher(expression).replaceAll(""));
            while (identifiers.find()) {
                String name = identifiers.group();
                if (Stream.of(prefixes).anyMatch(name::startsWith)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /** Mọi điều kiện {@code label="value"} trên các số liệu có tiền tố đã cho. */
    public static Set<LabelMatcher> labelMatchers(String... prefixes) {
        Set<LabelMatcher> matchers = new LinkedHashSet<>();
        for (String expression : expressions()) {
            Matcher selectors = SELECTOR.matcher(expression);
            while (selectors.find()) {
                String metric = selectors.group(1);
                if (Stream.of(prefixes).noneMatch(metric::startsWith)) {
                    continue;
                }
                Matcher labels = LABEL_EQUALS.matcher(selectors.group(2));
                while (labels.find()) {
                    if (!SCRAPE_LABELS.contains(labels.group(1))) {
                        matchers.add(new LabelMatcher(metric, labels.group(1), labels.group(2)));
                    }
                }
            }
        }
        return matchers;
    }

    /** {@code scrape_timeout} trong {@code prometheus.yml}: quá hạn này thì mất toàn bộ số liệu của lần đo. */
    public static Duration scrapeTimeout() {
        Map<String, Map<String, String>> document = new Yaml().load(read(ROOT.resolve("prometheus/prometheus.yml")));
        return Duration.parse("PT" + document.get("global").get("scrape_timeout"));
    }

    private static List<String> expressions() {
        List<String> expressions = new ArrayList<>();
        for (Path file : files(ROOT.resolve("prometheus/rules"), ".yml")) {
            Map<String, List<Map<String, List<Map<String, Object>>>>> document = new Yaml().load(read(file));
            document.get("groups").forEach(group -> group.get("rules").forEach(rule -> expressions.add((String) rule.get("expr"))));
        }
        for (Path file : files(ROOT.resolve("grafana/dashboards"), ".json")) {
            try {
                for (JsonNode expr : new ObjectMapper().readTree(read(file)).findValues("expr")) {
                    expressions.add(expr.asText());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return expressions;
    }

    private static List<Path> files(Path directory, String suffix) {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(f -> f.toString().endsWith(suffix)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
