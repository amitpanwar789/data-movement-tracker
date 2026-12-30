package com.datamovement.processor;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.datamovement.processor.ingest.EventParser;
import com.datamovement.processor.ingest.EventProcessor;
import com.datamovement.processor.ingest.ScanQueue;
import com.datamovement.processor.lineage.Linker;
import com.datamovement.processor.scan.DataType;
import com.datamovement.processor.scan.Fingerprinter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the whole service against real Postgres and Kafka. All subclasses share one application
 * context, so the containers start once. Tables and files are fresh for each test.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "FINGERPRINT_KEY=" + TestData.KEY, "CONTENT_KEY=" + TestData.CONTENT_KEY,
        // Tests start scanning and linking themselves.
        "SCAN_RETRY_SECONDS=3600", "SCAN_WORKERS=0", "LINK_WORKERS=0",
        // Spring Boot turns this off in tests.
        "management.prometheus.metrics.export.enabled=true"})
@AutoConfigureMockMvc
@Import(IntegrationTest.Containers.class)
public abstract class IntegrationTest {

    public static final OffsetDateTime START = OffsetDateTime.parse("2027-01-04T10:00:00Z");
    protected static final String YASH_AWS = "arn:aws:iam::111122223333:user/yash";
    protected static final String YASH_GATEWAY = "gwkey:yash-laptop";
    private static final Path OBJECTS = createObjectsDir();

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:16-alpine");
        }

        @Bean
        @ServiceConnection
        KafkaContainer kafka() {
            return new KafkaContainer("apache/kafka:4.4.0");
        }

        /** Docker Compose creates the topic in real use. */
        @Bean
        NewTopic topic() {
            return new NewTopic("activity.v1", 4, (short) 1);
        }

        @Bean
        NewTopic deadLetterTopic() {
            return new NewTopic("activity.v1.dlq", 4, (short) 1);
        }
    }

    @Autowired
    protected JdbcClient jdbc;
    @Autowired
    private EventParser parser;
    @Autowired
    private EventProcessor processor;
    @Autowired
    protected ScanQueue scans;
    @Autowired
    protected Linker linker;
    @Autowired
    private Fingerprinter fingerprinter;

    private final JsonMapper json = new JsonMapper();

    @DynamicPropertySource
    static void objectsDir(DynamicPropertyRegistry registry) {
        registry.add("OBJECTS_DIR", OBJECTS::toString);
    }

    private static Path createObjectsDir() {
        try {
            return Files.createTempDirectory("objects");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    protected void clearTables() {
        jdbc.sql("TRUNCATE events CASCADE").update();
    }

    /** Applies events directly, without Kafka, in the given order, and then adds the links. */
    protected void process(String... events) {
        save(events);
        linkAll();
    }

    /** Reads every waiting file, as the background workers would. */
    protected void scanAll() {
        while (scans.scanNext()) {
            // The next file.
        }
    }

    /** Handles every waiting file and note. */
    protected void linkAll() {
        scanAll();
        while (linker.linkNext()) {
            // The next note.
        }
    }

    /** Saves the events and reads their files. Their links are still missing. */
    protected void save(String... events) {
        for (String event : events) {
            saveUnread(event);
            scanAll();
        }
    }

    /** Only saves the event. Its file is not read yet. */
    protected void saveUnread(String event) {
        try {
            processor.process(parser.parse(event), event);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Files and events. A path is "bucket/key". Times are minutes after START.

    protected static void putFile(String path, String version, List<String> values) {
        putFile(path, version, ("id,value\n" + String.join("\n", values)).getBytes(UTF_8));
    }

    protected static void putFile(String path, String version, byte[] content) {
        try {
            Path file = OBJECTS.resolve(path).resolve(version);
            Files.createDirectories(file.getParent());
            Files.write(file, content);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** From now on the content cannot be fetched. */
    protected static void removeFile(String path, String version) {
        try {
            Files.deleteIfExists(OBJECTS.resolve(path).resolve(version));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes the file and returns its upload event. */
    protected String upload(String id, String rawId, int minute, String path, String version, List<String> values) {
        putFile(path, version, values);
        return s3(id, rawId, "OBJECT_UPLOADED", minute, object(path, version), null);
    }

    protected String upload(String id, String rawId, int minute, String path, String version, byte[] content) {
        putFile(path, version, content);
        return s3(id, rawId, "OBJECT_UPLOADED", minute, object(path, version), null);
    }

    /** Uploads one of the sample files. */
    protected String uploadSample(String id, String rawId, int minute, String path, String sample) {
        try {
            return upload(id, rawId, minute, path, "v1", Files.readAllBytes(TestData.FILES.resolve(sample)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    protected String read(String id, String rawId, int minute, String path, String version) {
        return s3(id, rawId, "OBJECT_READ", minute, object(path, version), null);
    }

    protected String copy(String id, int minute, String from, String fromVersion, String to, String toVersion) {
        return s3(id, "rahul", "OBJECT_COPIED", minute, object(to, toVersion), object(from, fromVersion));
    }

    protected String delete(String id, int minute, String path, String version) {
        return s3(id, "xena", "OBJECT_DELETED", minute, object(path, version), null);
    }

    protected String prompt(String id, int minute, String decision, String policyId, List<String> pans) {
        List<Map<String, Object>> findings = pans.isEmpty() ? List.of() : List.of(Map.of(
                "data_type", "IN_PAN",
                "distinct_count", pans.size(),
                "fingerprints", fingerprinter.fingerprints(DataType.IN_PAN, pans)));
        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("model", "example-model");
        prompt.put("redacted_text", "Summarise [IN_PAN]");
        prompt.put("decision", decision);
        prompt.put("policy_id", policyId);
        prompt.put("findings", findings);
        return event(id, "ai_gateway", YASH_GATEWAY, "PROMPT_SUBMITTED", minute, null, null, prompt);
    }

    private String s3(String id, String rawId, String action, int minute, Object resource, Object copySource) {
        return event(id, "aws_s3", rawId, action, minute, resource, copySource, null);
    }

    private String event(String id, String source, String rawId, String action, int minute,
                         Object resource, Object copySource, Object prompt) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("schema_version", 1);
        event.put("event_id", id);
        event.put("source", source);
        event.put("action", action);
        event.put("occurred_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(START.plusMinutes(minute)));
        event.put("actor", Map.of("raw_id", rawId));
        event.put("resource", resource);
        event.put("copy_source", copySource);
        event.put("prompt", prompt);
        return json.writeValueAsString(event);
    }

    private static Map<String, Object> object(String path, String version) {
        int slash = path.indexOf('/');
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("bucket", path.substring(0, slash));
        object.put("key", path.substring(slash + 1));
        object.put("version_id", version);
        return object;
    }

    @Autowired
    private MockMvcTester metrics;

    /** One number of the page that Prometheus reads, by its full name with labels. */
    protected double metric(String name) {
        String page = new String(metrics.get().uri("/actuator/prometheus").exchange().getResponse().getContentAsByteArray(), UTF_8);
        return page.lines().filter(line -> line.startsWith(name + " "))
                .mapToDouble(line -> Double.parseDouble(line.substring(name.length() + 1)))
                .findFirst().orElseThrow(() -> new AssertionError(name + " is not in\n" + page));
    }

    // ---- Looking at the result. Artifact ids are random, so links are described by event id.

    /** Child event id to "parent event id, method, confidence". */
    protected Map<String, String> links() {
        linkAll();
        Map<String, String> links = new TreeMap<>();
        jdbc.sql("""
                SELECT c.event_id AS child, concat_ws(' ', p.event_id, e.method, e.confidence) AS link
                FROM lineage_edges e
                JOIN artifacts c ON c.id = e.child_id
                JOIN artifacts p ON p.id = e.parent_id
                """).query(row -> {
            links.put(row.getString("child"), row.getString("link"));
        });
        return links;
    }

    protected Map<String, Object> evidenceFor(String childEventId) {
        String evidence = jdbc.sql("""
                SELECT e.evidence FROM lineage_edges e JOIN artifacts c ON c.id = e.child_id
                WHERE c.event_id = :eventId
                """).param("eventId", childEventId).query(String.class).single();
        return json.readValue(evidence, new TypeReference<>() {});
    }

    protected String artifactId(String eventId) {
        return jdbc.sql("SELECT id FROM artifacts WHERE event_id = :id").param("id", eventId)
                .query(String.class).single();
    }

    protected int count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }
}
