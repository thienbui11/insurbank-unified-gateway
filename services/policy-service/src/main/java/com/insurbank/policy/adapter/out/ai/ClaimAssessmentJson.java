package com.insurbank.policy.adapter.out.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.AssessmentDecision;
import com.insurbank.policy.domain.model.IncidentFacts;
import com.insurbank.policy.domain.model.Money;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Đọc {@code ClaimAssessment} (hợp đồng {@code contracts/openapi/ai-service.yaml}) thành {@link Assessment}, và ghi/đọc
 * {@link IncidentFacts} theo đúng dạng object {@code incident} của {@code AssessClaimRequest}.
 *
 * <p>Dùng chung cho client AI (đọc phản hồi) và adapter persistence (cột JSONB {@code assessment}, {@code incident}):
 * một chỗ đọc duy nhất nên báo cáo đọc lại từ DB ra đúng như lúc nhận.
 */
@Component
public final class ClaimAssessmentJson {

    private final ObjectMapper json;

    public ClaimAssessmentJson(ObjectMapper json) {
        this.json = Objects.requireNonNull(json);
    }

    /** @throws IllegalArgumentException JSON không đúng hợp đồng (thiếu trường bắt buộc, tiền không phải chuỗi) */
    public Assessment parseAssessment(String raw) {
        try {
            JsonNode node = json.readTree(raw);
            String currency = text(node, "currency");
            JsonNode fraud = node.path("fraud");
            List<String> clauses = new ArrayList<>();
            node.path("citedClauses").forEach(c -> clauses.add(c.asText()));
            List<String> signals = new ArrayList<>();
            for (JsonNode signal : fraud.path("signals")) {
                String code = text(signal, "code");
                if (code != null) {
                    signals.add(code);
                }
            }
            return new Assessment(
                    UUID.fromString(required(node, "assessmentId")),
                    AssessmentDecision.valueOf(required(node, "decision")),
                    money(node, "claimedAmount", currency),
                    money(node, "coveredAmount", currency),
                    money(node, "approvedAmount", currency),
                    fraud.isObject() ? fraud.path("score").intValue() : null,
                    clauses,
                    signals,
                    raw);
        } catch (JsonProcessingException | RuntimeException e) {
            throw new IllegalArgumentException("Báo cáo thẩm định sai hợp đồng: " + e.getMessage(), e);
        }
    }

    public ObjectNode incidentNode(IncidentFacts incident) {
        ObjectNode node = json.createObjectNode();
        node.put("declaredDate", incident.declaredDate() == null ? null : incident.declaredDate().toString());
        node.put("photoExifDate", incident.photoExifDate() == null ? null : incident.photoExifDate().toString());
        node.put("alcoholMgPerL", incident.alcoholMgPerL());
        node.put("driverLicenceValid", incident.driverLicenceValid());
        node.put("garageIsPartner", incident.garageIsPartner());
        node.put("preRepairSurvey", incident.preRepairSurvey());
        return node;
    }

    public String writeIncident(IncidentFacts incident) {
        return incident == null ? null : incidentNode(incident).toString();
    }

    public IncidentFacts parseIncident(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            JsonNode node = json.readTree(raw);
            return new IncidentFacts(
                    date(node, "declaredDate"),
                    date(node, "photoExifDate"),
                    node.path("alcoholMgPerL").isNumber() ? node.path("alcoholMgPerL").decimalValue() : null,
                    bool(node, "driverLicenceValid"),
                    bool(node, "garageIsPartner"),
                    bool(node, "preRepairSurvey"));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("incident sai dạng JSON", e);
        }
    }

    private static Money money(JsonNode node, String field, String currency) {
        JsonNode value = node.path(field);
        if (value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field + " phải là chuỗi thập phân");
        }
        return Money.of(new BigDecimal(value.asText()), Objects.requireNonNull(currency, "currency"));
    }

    private static String required(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            throw new IllegalArgumentException("thiếu " + field);
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static LocalDate date(JsonNode node, String field) {
        String value = text(node, field);
        return value == null ? null : LocalDate.parse(value);
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.booleanValue() : null;
    }
}
