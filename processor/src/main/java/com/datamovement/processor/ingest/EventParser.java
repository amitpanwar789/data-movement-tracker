package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/** Checks a message against the contract schema, then maps it to {@link ActivityEvent}. */
@Component
public class EventParser {

    private final JsonMapper json = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private final Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(EventParser.class.getResourceAsStream("/event.schema.json"));

    public ActivityEvent parse(String message) throws InvalidEventException {
        if (message == null) {
            throw new InvalidEventException();
        }
        try {
            JsonNode tree = json.readTree(message);
            // "format" (used for the date) is ignored by default in this version of JSON Schema.
            if (!schema.validate(tree, context -> context.executionConfig(c -> c.formatAssertionsEnabled(true))).isEmpty()) {
                throw new InvalidEventException();
            }
            ActivityEvent event = json.treeToValue(tree, ActivityEvent.class);
            if (tooLong(event.actor().rawId(), 2048) || tooLong(event.resource()) || tooLong(event.copySource())) {
                throw new InvalidEventException();
            }
            return event;
        } catch (JacksonException e) {
            throw new InvalidEventException();
        }
    }

    /**
     * Postgres cannot index values over about 2,700 bytes. The schema limits characters, but one
     * character can take several bytes, so the bytes are checked here.
     */
    private static boolean tooLong(String value, int maxBytes) {
        return value != null && value.getBytes(StandardCharsets.UTF_8).length > maxBytes;
    }

    private static boolean tooLong(ObjectRef object) {
        return object != null
                && (tooLong(object.bucket(), 255) || tooLong(object.key(), 1024) || tooLong(object.versionId(), 1024));
    }
}
