package com.datamovement.processor.ingest;

import com.datamovement.processor.policy.Policy;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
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
            // HLD 4.3 allows a null policy_id only for ALLOW; the schema does not check this.
            if (event.prompt() != null && event.prompt().policyId() == null
                    && event.prompt().decision() != Policy.Action.ALLOW) {
                throw new InvalidEventException();
            }
            return event;
        } catch (JacksonException e) {
            throw new InvalidEventException();
        }
    }
}
