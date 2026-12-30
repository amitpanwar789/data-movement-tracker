package com.datamovement.processor.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.datamovement.processor.ConfigFiles;
import com.datamovement.processor.TestData;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.ingest.Identities;
import com.datamovement.processor.policy.Policy.Severity;
import com.datamovement.processor.scan.DataType;
import com.datamovement.processor.scan.Finding;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Starts from copies of the real files in config/ and breaks one thing at a time. */
class ConfigurationTest {

    private static final Path REAL_CONFIG = Path.of("../config");

    @TempDir
    Path dir;

    @BeforeEach
    void copyRealFiles() throws IOException {
        for (String name : List.of("policies.yaml", "buckets.yaml", "identities.yaml")) {
            Files.copy(REAL_CONFIG.resolve(name), dir.resolve(name));
        }
    }

    private ConfigFiles files() {
        return new ConfigFiles(TestData.properties(dir, dir));
    }

    private void replace(String file, String target, String replacement) throws IOException {
        String before = Files.readString(dir.resolve(file));
        assertThat(before).contains(target);
        Files.writeString(dir.resolve(file), before.replace(target, replacement));
    }

    private static List<Finding> findings(DataType type, int count) {
        return List.of(new Finding(type, count, Set.of()));
    }

    @Test
    void appliesTheRealS3Policy() {
        Policies policies = new Policies(files());

        assertThat(policies.matchingS3Policies("public-site", findings(DataType.CARD, 1)))
                .extracting(Policy::id).containsExactly("sensitive-file-in-public-bucket");
        assertThat(policies.matchingS3Policies("public-site", List.of())).isEmpty();
        assertThat(policies.matchingS3Policies("prod-data", findings(DataType.CARD, 1))).isEmpty();
        assertThat(policies.matchingS3Policies("unlisted", findings(DataType.CARD, 1))).isEmpty();
    }

    @Test
    void addsUpTheCountsOfTheListedTypes() throws IOException {
        replace("policies.yaml", "data_types: [IN_PAN, AADHAAR, CARD]", "data_types: [IN_PAN, CARD]");
        replace("policies.yaml", "min_count: 1", "min_count: 5");
        Policies policies = new Policies(files());
        Finding pans = new Finding(DataType.IN_PAN, 3, Set.of());
        Finding aadhaars = new Finding(DataType.AADHAAR, 9, Set.of());

        assertThat(policies.matchingS3Policies("public-site",
                List.of(pans, aadhaars, new Finding(DataType.CARD, 2, Set.of())))).hasSize(1);
        assertThat(policies.matchingS3Policies("public-site",
                List.of(pans, aadhaars, new Finding(DataType.CARD, 1, Set.of())))).isEmpty();
    }

    @Test
    void looksUpSeverityAndDefaultsToHigh() throws IOException {
        replace("policies.yaml", "severity: HIGH", "severity: LOW");
        Policies policies = new Policies(files());

        assertThat(policies.severityOf("pan-in-prompt")).isEqualTo(Severity.LOW);
        assertThat(policies.severityOf("no-such-policy")).isEqualTo(Severity.HIGH);
    }

    @Test
    void joinsIdentitiesAndKeepsUnknownOnes() {
        Identities identities = new Identities(files());

        assertThat(identities.personFor("arn:aws:iam::111122223333:user/yash")).isEqualTo("yash");
        assertThat(identities.personFor("gwkey:yash-laptop")).isEqualTo("yash");
        assertThat(identities.personFor("gwkey:stranger")).isEqualTo("gwkey:stranger");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            policies.yaml | severity: HIGH                | severity: URGENT
            policies.yaml | severity: HIGH                | sevrity: HIGH
            policies.yaml | severity: HIGH                | severity: 2
            policies.yaml | action: BLOCK                 | action: DESTROY
            policies.yaml | action: ALERT                 | action: BLOCK
            policies.yaml | source: aws_s3                | source: gcs
            policies.yaml | source: aws_s3                | source: ai_gateway
            policies.yaml | min_count: 5                  | min_count: 0
            policies.yaml | min_count: 5                  | min_count: many
            policies.yaml | min_count: 5                  | max_count: 5
            policies.yaml | data_types: [IN_PAN]          | data_types: []
            policies.yaml | data_types: [IN_PAN]          | data_types: [PASSPORT]
            policies.yaml | bucket_label: public          | bucket_label: secret
            policies.yaml | sensitive-file-in-public-bucket | pan-in-prompt
            policies.yaml | policies:                     | rules:
            buckets.yaml  | public-site: public           | public-site: open
            buckets.yaml  | public-site: public           | prod-data: public
            """)
    void rejectsInvalidPolicyAndBucketFiles(String file, String target, String replacement) throws IOException {
        replace(file, target, replacement);
        assertThatIllegalStateException().isThrownBy(() -> new Policies(files()));
    }

    @Test
    void rejectsAnEmptyPolicyList() throws IOException {
        Files.writeString(dir.resolve("policies.yaml"), "policies: []");
        assertThatIllegalStateException().isThrownBy(() -> new Policies(files()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "people:", "people: [{id: a}]", "people: [{id: a, raw_ids: [x], role: b}]",
        "people: [{id: a, raw_ids: [x]}, {id: b, raw_ids: [x]}]"})
    void rejectsInvalidIdentities(String content) throws IOException {
        Files.writeString(dir.resolve("identities.yaml"), content);
        assertThatIllegalStateException().isThrownBy(() -> new Identities(files()));
    }

    @Test
    void rejectsAMissingFile() throws IOException {
        Files.delete(dir.resolve("buckets.yaml"));
        assertThatIllegalStateException().isThrownBy(() -> new Policies(files()));
    }

    @EnableConfigurationProperties(TrackerProperties.class)
    static class PropertiesOnly {}

    /** Uses the real application.yaml, so it also checks the environment variable names. */
    private final ApplicationContextRunner startup = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
            .withUserConfiguration(PropertiesOnly.class);

    private static final String[] KEYS = {"FINGERPRINT_KEY=k", "CONTENT_KEY=" + TestData.CONTENT_KEY};

    @Test
    void startsOnlyWithBothKeys() {
        startup.run(context -> assertThat(context).hasFailed());
        startup.withPropertyValues("FINGERPRINT_KEY=k").run(context -> assertThat(context).hasFailed());
        startup.withPropertyValues("FINGERPRINT_KEY=k", "CONTENT_KEY=short").run(context -> assertThat(context).hasFailed());
        startup.withPropertyValues("FINGERPRINT_KEY=", KEYS[1]).run(context -> assertThat(context).hasFailed());
        startup.withPropertyValues(KEYS).run(context -> {
            TrackerProperties properties = context.getBean(TrackerProperties.class);
            assertThat(properties.lineage()).isEqualTo(new TrackerProperties.Lineage(24, 10, 0.5));
            assertThat(properties.scan()).isEqualTo(new TrackerProperties.Scan(4, 5, 60, 30, 512));
            assertThat(properties.kafkaTopic()).isEqualTo("activity.v1");
            assertThat(properties.configDir()).isEqualTo("../config");
            assertThat(properties.toString()).doesNotContain("Key").doesNotContain(TestData.CONTENT_KEY);
        });
    }

    /** They are in the public docker-compose.yml. */
    @ParameterizedTest
    @ValueSource(strings = {"FINGERPRINT_KEY=local-demo-fingerprint-key", "CONTENT_KEY=local-demo-content-key-that-is-public"})
    void acceptsTheDemoKeysOnlyInADemo(String demoKey) {
        startup.withPropertyValues(KEYS).withPropertyValues(demoKey).run(context -> assertThat(context).hasFailed());
        startup.withPropertyValues(KEYS).withPropertyValues(demoKey, "ALLOW_DEMO_KEYS=true")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LINEAGE_WINDOW_HOURS=0", "LINEAGE_MIN_SHARED=-1", "LINEAGE_MIN_CONTAINMENT=0",
        "LINEAGE_MIN_CONTAINMENT=1.1", "LINEAGE_MIN_SHARED=ten", "SCAN_WORKERS=-1", "SCAN_READ_SECONDS=0", "SCAN_MEMORY_MB=10"})
    void rejectsInvalidSettings(String setting) {
        startup.withPropertyValues(KEYS).withPropertyValues(setting).run(context -> assertThat(context).hasFailed());
    }
}
