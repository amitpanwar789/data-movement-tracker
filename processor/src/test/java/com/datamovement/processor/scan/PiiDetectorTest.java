package com.datamovement.processor.scan;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/** Runs every case in the contract file shared with the Go gateway. */
class PiiDetectorTest {

    record ContractFile(String fingerprintKey, List<FingerprintCase> fingerprints, List<DetectionCase> cases) {}

    record FingerprintCase(DataType dataType, String value, String fingerprint) {}

    record DetectionCase(String name, String text, Map<DataType, List<String>> values, String redacted) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final ContractFile CONTRACT = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build()
            .readValue(TestData.CONTRACTS.resolve("pii-test-cases.json").toFile(), ContractFile.class);

    static Stream<DetectionCase> detectionCases() {
        return CONTRACT.cases().stream();
    }

    static Stream<FingerprintCase> fingerprintCases() {
        return CONTRACT.fingerprints().stream();
    }

    @Test
    void contractFileIsNotEmpty() {
        assertThat(CONTRACT.cases()).hasSizeGreaterThan(80);
        assertThat(CONTRACT.fingerprintKey()).isEqualTo(TestData.KEY);
    }

    @ParameterizedTest
    @MethodSource("detectionCases")
    void detects(DetectionCase expected) {
        PiiDetector.Detection actual = PiiDetector.detect(expected.text());

        assertThat(actual.redacted()).isEqualTo(expected.redacted());
        assertThat(actual.values()).hasSameSizeAs(expected.values());
        expected.values().forEach((type, values) ->
                assertThat(actual.values().get(type)).containsExactlyElementsOf(values));
    }

    @ParameterizedTest
    @MethodSource("fingerprintCases")
    void fingerprints(FingerprintCase expected) {
        Fingerprinter fingerprinter = new Fingerprinter(TestData.properties(Path.of("."), Path.of(".")));

        assertThat(fingerprinter.fingerprints(expected.dataType(), List.of(expected.value())))
                .containsExactly(expected.fingerprint());
    }
}
