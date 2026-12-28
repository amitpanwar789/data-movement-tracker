package com.datamovement.processor.api;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import com.datamovement.processor.TestData;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

class ApiIT extends IntegrationTest {

    private static final JsonNode SCHEMAS = new YAMLMapper()
            .readTree(TestData.CONTRACTS.resolve("openapi.yaml").toFile()).at("/components/schemas");

    @Autowired
    private MockMvcTester api;

    private JsonNode get(String path) {
        MvcTestResult result = api.get().uri(path).exchange();
        assertThat(result).hasStatusOk().hasContentTypeCompatibleWith("application/json");
        return new JsonMapper().readTree(result.getResponse().getContentAsByteArray());
    }

    /** Xena uploads to the public bucket, Yash reads it and pastes part of it into a prompt. */
    private void storeMainStory() {
        process(upload("s3:up", "arn:aws:iam::111122223333:user/xena", 0, "public-site/2027/a.csv", "v1", pans(0, 50)),
                read("s3:read", YASH_AWS, 5, "public-site/2027/a.csv", null),
                prompt("ai:p", 17, "BLOCK", "pan-in-prompt", pans(0, 40)));
    }

    private static void assertFields(JsonNode actual, String schemaName) {
        assertThat(actual.propertyNames())
                .containsExactlyInAnyOrderElementsOf(SCHEMAS.at("/" + schemaName + "/properties").propertyNames());
    }

    private static List<String> values(JsonNode array, String field) {
        return array.valueStream().map(item -> item.get(field).asString()).toList();
    }

    @Test
    void listsEventsLatestFirst() {
        storeMainStory();

        JsonNode events = get("/api/events");
        assertThat(values(events, "event_id")).containsExactly("ai:p", "s3:read", "s3:up");
        assertFields(events.get(1), "Event");
        assertThat(events.get(1).get("person_id").asString()).isEqualTo("yash");
        assertThat(events.get(1).get("occurred_at").asString()).isEqualTo("2027-01-04T10:05:00Z");
        assertThat(events.get(1).at("/payload/resource/bucket").asString()).isEqualTo("public-site");
        assertThat(values(get("/api/events?limit=1"), "event_id")).containsExactly("ai:p");
    }

    @Test
    void listsFileVersionsNewestFirst() {
        process(upload("s3:v1", "xena", 0, "prod-data/2027/a.csv", "v1", pans(0, 3)),
                upload("s3:v2", "xena", 5, "prod-data/2027/a.csv", "v2", pans(0, 4)),
                upload("s3:other", "xena", 5, "prod-data/b.csv", "v1", pans(0, 4)));

        JsonNode versions = get("/api/artifacts?bucket=prod-data&key=2027/a.csv");
        assertThat(values(versions, "version_id")).containsExactly("v2", "v1");
        assertFields(versions.get(0), "Artifact");
        assertThat(get("/api/artifacts?bucket=prod-data&key=none")).isEmpty();
    }

    @Test
    void returnsOneArtifact() {
        storeMainStory();

        JsonNode file = get("/api/artifacts/" + artifactId("s3:up"));
        assertFields(file, "Artifact");
        assertThat(file.get("label").asString()).isEqualTo("public-site/2027/a.csv");
        assertThat(file.get("key").asString()).isEqualTo("2027/a.csv");
        assertThat(file.get("scan_status").asString()).isEqualTo("SCANNED");
        assertThat(file.get("deleted_at").isNull()).isTrue();
        assertThat(file.get("findings").toString()).isEqualTo("[{\"data_type\":\"IN_PAN\",\"distinct_count\":50}]");

        JsonNode prompt = get("/api/artifacts/" + artifactId("ai:p"));
        assertThat(prompt.get("label").asString()).isEqualTo("AI prompt");
        assertThat(prompt.get("bucket").isNull()).isTrue();
    }

    @Test
    void marksOnlyTheDeletedVersionAndKeepsItsHistory() {
        process(upload("s3:v1", "xena", 0, "prod-data/a.csv", "v1", pans(0, 3)),
                upload("s3:v2", "xena", 5, "prod-data/a.csv", "v2", pans(0, 3)),
                delete("s3:del", 10, "prod-data/a.csv", null));

        assertThat(get("/api/artifacts/" + artifactId("s3:v2")).get("deleted_at").asString())
                .isEqualTo("2027-01-04T10:10:00Z");
        assertThat(get("/api/artifacts/" + artifactId("s3:v1")).get("deleted_at").isNull()).isTrue();
        assertThat(count("fingerprints")).isEqualTo(6);

        process(delete("s3:del1", 11, "prod-data/a.csv", "v1"));
        assertThat(get("/api/artifacts/" + artifactId("s3:v1")).get("deleted_at").asString())
                .isEqualTo("2027-01-04T10:11:00Z");
    }

    @Test
    void returnsLineage() {
        storeMainStory();

        JsonNode lineage = get("/api/artifacts/" + artifactId("ai:p") + "/lineage");
        assertFields(lineage, "Lineage");
        assertThat(lineage.get("artifact_id").asString()).isEqualTo(artifactId("ai:p"));
        assertThat(values(lineage.get("nodes"), "label")).containsExactly("public-site/2027/a.csv", "AI prompt");
        assertFields(lineage.at("/nodes/0"), "Lineage/properties/nodes/items");
        JsonNode edge = lineage.at("/edges/0");
        assertFields(edge, "Lineage/properties/edges/items");
        assertThat(edge.get("parent_id").asString()).isEqualTo(artifactId("s3:up"));
        assertThat(edge.at("/evidence/shared_values").asInt()).isEqualTo(40);
    }

    @Test
    void returnsAlertsAndTheirLineage() {
        process(upload("s3:private", "xena", 0, "prod-data/a.csv", "v1", pans(0, 5)),
                prompt("ai:clean", 1, "ALLOW", null, List.of()));
        assertThat(get("/api/alerts")).isEmpty();

        storeMainStory();
        process(prompt("ai:other", 18, "REDACT", "newer-policy", pans(0, 1)));

        JsonNode alerts = get("/api/alerts");
        assertThat(values(alerts, "event_id")).containsExactly("ai:other", "ai:p", "s3:up");
        assertThat(values(alerts, "severity")).containsExactly("HIGH", "HIGH", "CRITICAL");
        assertThat(values(alerts, "action_taken")).containsExactly("REDACT", "BLOCK", "ALERT");
        assertThat(values(alerts, "person_id")).containsExactly("yash", "yash", "xena");
        assertThat(values(alerts, "artifact_label")).containsExactly("AI prompt", "AI prompt", "public-site/2027/a.csv");
        assertFields(alerts.get(0), "Alert");
        assertThat(values(get("/api/alerts?limit=1"), "event_id")).containsExactly("ai:other");

        JsonNode detail = get("/api/alerts/" + alerts.get(1).get("id").asString());
        assertThat(detail.get("policy_id").asString()).isEqualTo("pan-in-prompt");
        assertThat(detail.at("/lineage/edges/0/method").asString()).isEqualTo("PII_OVERLAP");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/artifacts/%s", "/api/artifacts/%s/lineage", "/api/alerts/%s"})
    void answers404ForUnknownIdsAnd400ForMalformedOnes(String path) {
        assertThat(api.get().uri(path.formatted(UUID.randomUUID()))).hasStatus(404);
        assertThat(api.get().uri(path.formatted("not-a-uuid"))).hasStatus(400);
        assertThat(api.get().uri(path.formatted("1-1-1-1-1"))).hasStatus(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/events?limit=0", "/api/events?limit=501", "/api/events?limit=x",
        "/api/alerts?limit=0", "/api/alerts?limit=501", "/api/artifacts?bucket=b", "/api/artifacts?key=k"})
    void answers400ForBadParameters(String path) {
        assertThat(api.get().uri(path)).hasStatus(400);
    }

    @Test
    void reportsHealth() {
        assertThat(api.get().uri("/actuator/health")).hasStatusOk().bodyJson().extractingPath("status").isEqualTo("UP");
    }
}
