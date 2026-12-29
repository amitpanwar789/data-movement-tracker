package com.datamovement.processor.api;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import com.datamovement.processor.TestData;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
        return body(result);
    }

    private static JsonNode body(MvcTestResult result) {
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
        assertFields(events.get(1).get("payload"), "Payload");
        assertThat(values(get("/api/events?limit=1"), "event_id")).containsExactly("ai:p");
    }

    @Test
    void filtersEventsByPersonAndAction() {
        storeMainStory();
        process(read("s3:read-later", YASH_AWS, 20, "public-site/2027/a.csv", null));

        assertThat(values(get("/api/events?person=yash"), "event_id")).containsExactly("s3:read-later", "ai:p", "s3:read");
        assertThat(values(get("/api/events?action=OBJECT_UPLOADED"), "event_id")).containsExactly("s3:up");
        assertThat(values(get("/api/events?person=yash&action=OBJECT_READ"), "event_id"))
                .containsExactly("s3:read-later", "s3:read");
        assertThat(values(get("/api/events?person=yash&action=OBJECT_READ&limit=1"), "event_id"))
                .containsExactly("s3:read-later");
        assertThat(get("/api/events?person=xena&action=OBJECT_READ")).isEmpty();
        assertThat(get("/api/events?person=yas")).as("person is an exact match").isEmpty();
    }

    @Test
    void returnsOneEventWithTheArtifactItCreated() {
        storeMainStory();
        process(delete("s3:del", 20, "public-site/2027/a.csv", null));

        JsonNode upload = get("/api/events/s3:up");
        assertFields(upload, "Event");
        assertThat(upload.get("person_id").asString()).isEqualTo("xena");
        assertThat(upload.get("artifact_id").asString()).isEqualTo(artifactId("s3:up"));
        assertThat(get("/api/events/ai:p").get("artifact_id").asString()).isEqualTo(artifactId("ai:p"));
        assertThat(get("/api/events/s3:read").get("artifact_id").isNull()).isTrue();
        assertThat(get("/api/events/s3:del").get("artifact_id").isNull()).isTrue();
        assertThat(api.get().uri("/api/events/s3:none")).hasStatus(404);
    }

    @Test
    void listsEveryPersonOnceInOrder() {
        assertThat(get("/api/people")).isEmpty();

        storeMainStory();
        process(read("s3:stranger", "stranger", 6, "public-site/2027/a.csv", null));

        assertThat(get("/api/people").toString()).isEqualTo("[\"stranger\",\"xena\",\"yash\"]");
    }

    @Test
    void listsTheNewestVersionOfEachFile() {
        process(upload("s3:v1", "xena", 0, "public-site/a.csv", "v1", pans(0, 3)),
                upload("s3:other", "xena", 3, "unlisted/a.csv", "v1", List.of()),
                upload("s3:v2", "rahul", 5, "public-site/a.csv", "v2", pans(0, 4)),
                prompt("ai:p", 6, "ALLOW", null, List.of()),
                delete("s3:del", 7, "public-site/a.csv", null));

        JsonNode files = get("/api/files");
        assertThat(values(files, "label")).containsExactly("public-site/a.csv", "unlisted/a.csv");
        assertThat(values(files, "bucket_label")).containsExactly("public", "private");
        assertThat(values(files, "versions")).containsExactly("2", "1");

        JsonNode file = files.get(0);
        assertFields(file, "File");
        assertFields(file.at("/findings/0"), "Finding");
        assertThat(file.get("id").asString()).isEqualTo(artifactId("s3:v2"));
        assertThat(file.get("version_id").asString()).isEqualTo("v2");
        assertThat(file.get("person_id").asString()).isEqualTo("rahul");
        assertThat(file.get("deleted_at").asString()).isEqualTo("2027-01-04T10:07:00Z");
        assertThat(file.at("/findings/0/distinct_count").asInt()).isEqualTo(4);
        assertThat(values(get("/api/files?limit=1"), "label")).containsExactly("public-site/a.csv");
    }

    @Test
    void picksTheSameNewestVersionAsTheVersionListWhenTimesAreEqual() {
        process(upload("s3:b", "xena", 0, "prod-data/a.csv", "v1", List.of()),
                upload("s3:a", "xena", 0, "prod-data/a.csv", "v2", List.of()));

        assertThat(values(get("/api/files"), "event_id")).containsExactly("s3:b");
        assertThat(values(get("/api/artifacts?bucket=prod-data&key=a.csv"), "event_id")).containsExactly("s3:b", "s3:a");
    }

    @Test
    void sensitiveFilesAreThoseWhoseNewestVersionHasFindings() {
        process(upload("s3:cleaned1", "xena", 0, "prod-data/cleaned.csv", "v1", pans(0, 3)),
                upload("s3:cleaned2", "xena", 1, "prod-data/cleaned.csv", "v2", List.of()),
                upload("s3:leaked1", "xena", 2, "prod-data/leaked.csv", "v1", List.of()),
                upload("s3:leaked2", "xena", 3, "prod-data/leaked.csv", "v2", pans(0, 3)),
                upload("s3:old", "xena", 4, "team-data/old.csv", "v1", pans(0, 3)));

        assertThat(values(get("/api/files?sensitive=true"), "event_id")).containsExactly("s3:old", "s3:leaked2");
        assertThat(values(get("/api/files?sensitive=true&q=prod"), "event_id")).containsExactly("s3:leaked2");
        assertThat(values(get("/api/files?sensitive=false"), "event_id"))
                .containsExactly("s3:old", "s3:leaked2", "s3:cleaned2");
    }

    /** The URI variable is encoded by the test client, as a browser would do it. */
    @ParameterizedTest
    @CsvSource({
        "CUSTOMERS,      prod-data/Customers_100%.csv",
        "data/cust,      prod-data/Customers_100%.csv",
        "%,              prod-data/Customers_100%.csv",
        "s_1,            prod-data/Customers_100%.csv",
        "\\,              team-data/back\\slash.csv",
        "team-data,      team-data/back\\slash.csv",
        "prod%csv,",
        "no-such-file,"})
    void searchesFilesForPlainText(String text, String expected) {
        process(upload("s3:1", "xena", 0, "prod-data/Customers_100%.csv", "v1", List.of()),
                upload("s3:2", "xena", 1, "team-data/back\\slash.csv", "v1", List.of()));

        MvcTestResult result = api.get().uri("/api/files?q={text}", text).exchange();
        assertThat(result).hasStatusOk();
        assertThat(values(body(result), "label")).isEqualTo(expected == null ? List.of() : List.of(expected));
    }

    @Test
    void countsWhatMovedOutOfAnyVersion() {
        process(upload("s3:v1", "xena", 0, "prod-data/a.csv", "v1", pans(0, 20)),
                copy("s3:old-copy", 1, "prod-data/a.csv", "v1", "team-data/old.csv", "v1"),
                upload("s3:v2", "xena", 2, "prod-data/a.csv", "v2", pans(20, 40)),
                copy("s3:copy", 3, "prod-data/a.csv", "v2", "team-data/b.csv", "v1"),
                copy("s3:copy-of-copy", 4, "team-data/b.csv", "v1", "team-data/c.csv", "v1"),
                read("s3:read", YASH_AWS, 5, "prod-data/a.csv", "v2"),
                prompt("ai:p", 6, "BLOCK", "pan-in-prompt", pans(20, 40)),
                upload("s3:v3", YASH_AWS, 7, "prod-data/a.csv", "v3", pans(20, 41)));

        assertThat(links()).containsEntry("s3:v3", "s3:v2 PII_OVERLAP PROBABLE");
        JsonNode files = get("/api/files");
        assertThat(values(files, "label"))
                .containsExactly("prod-data/a.csv", "team-data/c.csv", "team-data/b.csv", "team-data/old.csv");
        // a.csv: two copies and one prompt. Not the copy of a copy, and not its own next version.
        assertThat(values(files, "moved_to")).containsExactly("3", "0", "1", "0");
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
        assertThat(file.get("bucket_label").asString()).isEqualTo("public");
        assertThat(file.get("deleted_at").isNull()).isTrue();
        assertThat(file.get("findings").toString()).isEqualTo("[{\"data_type\":\"IN_PAN\",\"distinct_count\":50}]");

        JsonNode prompt = get("/api/artifacts/" + artifactId("ai:p"));
        assertThat(prompt.get("label").asString()).isEqualTo("AI prompt");
        assertFields(prompt, "Artifact");
        assertThat(prompt.get("bucket").isNull()).isTrue();
        assertThat(prompt.get("bucket_label").isNull()).isTrue();

        process(upload("s3:unlisted", "xena", 20, "unlisted/a.csv", "v1", List.of()));
        assertThat(get("/api/artifacts/" + artifactId("s3:unlisted")).get("bucket_label").asString()).isEqualTo("private");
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

    @Test
    void filtersAlertsBySeverityPersonAndEvent() {
        storeMainStory();
        process(prompt("ai:other", 18, "REDACT", "pan-in-prompt", pans(0, 1)),
                upload("s3:yash", YASH_AWS, 19, "public-site/b.csv", "v1", pans(0, 1)));

        assertThat(values(get("/api/alerts?severity=CRITICAL"), "event_id")).containsExactly("s3:yash", "s3:up");
        assertThat(values(get("/api/alerts?person=yash"), "event_id")).containsExactly("s3:yash", "ai:other", "ai:p");
        assertThat(values(get("/api/alerts?event_id=ai:p"), "event_id")).containsExactly("ai:p");
        assertThat(values(get("/api/alerts?severity=HIGH&person=yash&limit=1"), "event_id")).containsExactly("ai:other");
        assertThat(values(get("/api/alerts?severity=CRITICAL&person=yash&event_id=s3:yash"), "event_id"))
                .containsExactly("s3:yash");
        assertThat(get("/api/alerts?severity=LOW")).isEmpty();
        assertThat(get("/api/alerts?severity=HIGH&event_id=s3:up")).isEmpty();
        assertThat(get("/api/alerts?event_id=s3:read")).isEmpty();
    }

    @Test
    void listsThePoliciesInFileOrder() {
        JsonNode policies = get("/api/policies");

        assertThat(values(policies, "id")).containsExactly("pan-in-prompt", "sensitive-file-in-public-bucket");
        assertFields(policies.get(0), "Policy");
        assertThat(policies.get(0).get("bucket_label").isNull()).isTrue();
        assertThat(policies.get(1).toString()).isEqualTo("""
                {"id":"sensitive-file-in-public-bucket","source":"aws_s3","data_types":["AADHAAR","CARD","IN_PAN"],\
                "min_count":1,"bucket_label":"public","action":"ALERT","severity":"CRITICAL"}""");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/artifacts/%s", "/api/artifacts/%s/lineage", "/api/alerts/%s"})
    void answers404ForUnknownIdsAnd400ForMalformedOnes(String path) {
        assertThat(api.get().uri(path.formatted(UUID.randomUUID()))).hasStatus(404);
        assertThat(api.get().uri(path.formatted("not-a-uuid"))).hasStatus(400);
        assertThat(api.get().uri(path.formatted("1-1-1-1-1"))).hasStatus(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/files?q={nul}", "/api/events?person={nul}", "/api/alerts?person={nul}",
        "/api/alerts?event_id={nul}", "/api/artifacts?bucket=b&key={nul}"})
    void answers400ForTextThatPostgresCannotHold(String path) {
        assertThat(api.get().uri(path, "\0")).hasStatus(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/events?limit=0", "/api/events?limit=501", "/api/events?limit=x",
        "/api/alerts?limit=0", "/api/alerts?limit=501", "/api/artifacts?bucket=b", "/api/artifacts?key=k",
        "/api/events?action=OBJECT_MOVED", "/api/events?action=object_read", "/api/alerts?severity=URGENT",
        "/api/files?limit=0", "/api/files?limit=501", "/api/files?sensitive=maybe"})
    void answers400ForBadParameters(String path) {
        assertThat(api.get().uri(path)).hasStatus(400);
    }

    @Test
    void reportsHealth() {
        assertThat(api.get().uri("/actuator/health")).hasStatusOk().bodyJson().extractingPath("status").isEqualTo("UP");
    }
}
