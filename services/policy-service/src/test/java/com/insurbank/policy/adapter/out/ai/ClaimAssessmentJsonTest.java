package com.insurbank.policy.adapter.out.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.domain.model.Assessment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClaimAssessmentJsonTest {

    private final ClaimAssessmentJson json = new ClaimAssessmentJson(new ObjectMapper());

    private Assessment parse(String fraud) {
        return json.parseAssessment("""
                {"assessmentId": "01a2baa8-78c0-7a3b-bc71-747734c636cb", "decision": "MANUAL_REVIEW", "currency": "VND",
                 "claimedAmount": "1200000.00", "coveredAmount": null, "approvedAmount": null,
                 "citedClauses": ["SK-4.3"], "fraud": %s}
                """.formatted(fraud));
    }

    @Test
    @DisplayName("Mã tín hiệu giữ nguyên thứ tự báo cáo; mã Policy chưa biết vẫn đọc được")
    void shouldReadSignalCodesInReportOrder() {
        Assessment parsed = parse("""
                {"score": 45, "signals": [{"code": "BEHAVIOR_ANOMALY", "weight": 25}, {"code": "NEW_SIGNAL"}]}
                """);

        assertThat(parsed.signals()).containsExactly("BEHAVIOR_ANOMALY", "NEW_SIGNAL");
        assertThat(parsed.fraudScore()).isEqualTo(45);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null",
        "{\"score\": 0}",
        "{\"score\": 0, \"signals\": null}",
        "{\"score\": 0, \"signals\": \"NOT_A_LIST\"}",
        "{\"score\": 0, \"signals\": [{\"weight\": 5}, {\"code\": null}, {\"code\": 7}, \"x\"]}"
    })
    @DisplayName("Báo cáo không có tín hiệu đọc được: danh sách rỗng, không ném lỗi, để hồ sơ vẫn mở được")
    void shouldReadNoSignalsFromIncompleteReport(String fraud) {
        assertThat(parse(fraud).signals()).isEmpty();
    }
}
