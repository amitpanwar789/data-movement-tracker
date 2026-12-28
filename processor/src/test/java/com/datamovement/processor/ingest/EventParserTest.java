package com.datamovement.processor.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.datamovement.processor.TestData;
import java.io.IOException;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class EventParserTest {

    private static final String COPY = """
            {"schema_version": 1, "event_id": "s3:1", "source": "aws_s3", "action": "OBJECT_COPIED",
             "occurred_at": "2027-01-04T10:05:00Z", "actor": {"raw_id": "rahul"},
             "resource": {"bucket": "team-data", "key": "temp.csv", "version_id": "v1"},
             "copy_source": {"bucket": "prod-data", "key": "customers.csv", "version_id": null},
             "prompt": null}""";
    private static final String PROMPT = """
            {"schema_version": 1, "event_id": "ai:1", "source": "ai_gateway", "action": "PROMPT_SUBMITTED",
             "occurred_at": "2027-01-04T10:17:00Z", "actor": {"raw_id": "gwkey:y"},
             "resource": null, "copy_source": null,
             "prompt": {"model": "m", "redacted_text": "hi", "decision": "BLOCK", "policy_id": "p", "findings": []}}""";

    private final EventParser parser = new EventParser();

    /** The Docker build cannot see contracts/, so the schema is copied. This catches a stale copy. */
    @Test
    void bundledSchemaIsTheContract() throws IOException {
        assertThat(getClass().getResourceAsStream("/event.schema.json"))
                .hasSameContentAs(Files.newInputStream(TestData.CONTRACTS.resolve("event.schema.json")));
    }

    @Test
    void mapsAValidEventAndIgnoresUnknownFields() throws Exception {
        ActivityEvent event = parser.parse(COPY.replace("\"prompt\": null", "\"prompt\": null, \"extra\": 1"));

        assertThat(event.action()).isEqualTo(ActivityEvent.Action.OBJECT_COPIED);
        assertThat(event.copySource()).isEqualTo(new ActivityEvent.ObjectRef("prod-data", "customers.csv", null));
        assertThat(event.occurredAt()).isEqualTo(OffsetDateTime.parse("2027-01-04T10:05:00Z"));
        assertThat(parser.parse(PROMPT).prompt().policyId()).isEqualTo("p");
    }

    @Test
    void readsOtherTimeZonesAsTheSameInstant() throws Exception {
        assertThat(parser.parse(COPY.replace("10:05:00Z", "15:35:00+05:30")).occurredAt())
                .isEqualTo(OffsetDateTime.parse("2027-01-04T10:05:00Z"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not json", "null", "[]", "{}", "{\"schema_version\": 1"})
    void rejectsUnreadableMessages(String message) {
        assertInvalid(message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', textBlock = """
            "schema_version": 1           | "schema_version": 2
            "version_id": "v1"            | "version_id": null
            "2027-01-04T10:05:00Z"        | "yesterday"
            "2027-01-04T10:05:00Z"        | ""
            "2027-01-04T10:05:00Z"        | "1767500000"
            "2027-01-04T10:05:00Z"        | 1767500000
            "OBJECT_COPIED"               | "OBJECT_READ"
            "OBJECT_COPIED"               | "OBJECT_RENAMED"
            "s3:1"                        | "1"
            "raw_id": "rahul"             | "raw_id": ""
            """)
    void rejectsEventsThatBreakTheSchema(String target, String replacement) {
        assertThat(COPY).contains(target);
        assertInvalid(COPY.replace(target, replacement));
    }

    @Test
    void rejectsADecisionWithoutItsPolicy() throws Exception {
        String noPolicy = PROMPT.replace("\"policy_id\": \"p\"", "\"policy_id\": null");
        assertInvalid(noPolicy);
        assertThat(parser.parse(noPolicy.replace("BLOCK", "ALLOW")).prompt().policyId()).isNull();
    }

    private void assertInvalid(String message) {
        assertThatExceptionOfType(InvalidEventException.class).isThrownBy(() -> parser.parse(message));
    }
}
