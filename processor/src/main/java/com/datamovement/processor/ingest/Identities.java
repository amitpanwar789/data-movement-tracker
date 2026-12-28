package com.datamovement.processor.ingest;

import com.datamovement.processor.ConfigFiles;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Maps an AWS or gateway identity to one person, using identities.yaml. */
@Component
public class Identities {

    record IdentitiesFile(List<Person> people) {}

    record Person(String id, List<String> rawIds) {}

    private final Map<String, String> personByRawId = new HashMap<>();

    public Identities(ConfigFiles files) {
        List<Person> people = files.read("identities.yaml", IdentitiesFile.class).people();
        if (people == null) {
            throw new IllegalStateException("identities.yaml: people is required");
        }
        for (Person person : people) {
            if (person == null || person.id() == null || person.id().isBlank() || person.rawIds() == null) {
                throw new IllegalStateException("identities.yaml: every person needs an id and raw_ids");
            }
            for (String rawId : person.rawIds()) {
                if (rawId == null || personByRawId.put(rawId, person.id()) != null) {
                    throw new IllegalStateException("identities.yaml: empty or repeated raw_id for " + person.id());
                }
            }
        }
    }

    public String personFor(String rawId) {
        return personByRawId.getOrDefault(rawId, rawId);
    }
}
