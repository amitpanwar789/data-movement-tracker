package com.datamovement.processor.lineage;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.lineage.ParentLink.Method;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ParentSelectorTest {

    private static final OffsetDateTime TEN = OffsetDateTime.parse("2027-01-04T10:00:00Z");

    private final ParentSelector selector = new ParentSelector(TestData.properties(Path.of("."), Path.of(".")));

    private static Candidate candidate(String readId, int hour, boolean sameContent, int shared) {
        return new Candidate(UUID.randomUUID(), readId, TEN.plusHours(hour), sameContent, shared);
    }

    @ParameterizedTest
    @CsvSource({
        "9,  9,  false", // too few shared values, although containment is 1.0
        "10, 10, true",
        "10, 20, true",  // containment exactly 0.5
        "10, 21, false",
        "99, 200, false",
        "0,  0,  false",
    })
    void needsBothThresholds(int shared, int childValues, boolean linked) {
        assertThat(selector.select(List.of(candidate("r", 0, false, shared)), childValues).isPresent()).isEqualTo(linked);
    }

    @Test
    void sameContentNeedsNoSharedValues() {
        assertThat(selector.select(List.of(candidate("r", 0, true, 0)), 0))
                .hasValueSatisfying(link -> assertThat(link.method()).isEqualTo(Method.SAME_CONTENT));
    }

    @Test
    void prefersSameContentThenContainmentThenLatestRead() {
        Candidate same = candidate("same", 0, true, 10);
        Candidate more = candidate("more", 1, false, 19);
        Candidate later = candidate("later", 3, false, 18);
        Candidate earlier = candidate("earlier", 2, false, 18);

        assertThat(chosen(earlier, later, more, same)).isEqualTo(same.artifactId());
        assertThat(chosen(more, later, earlier)).isEqualTo(more.artifactId());
        assertThat(chosen(earlier, later)).isEqualTo(later.artifactId());
        assertThat(chosen(later, earlier)).isEqualTo(later.artifactId());
    }

    private UUID chosen(Candidate... candidates) {
        return selector.select(List.of(candidates), 20).orElseThrow().parentId();
    }

    @Test
    void explainsTheLink() {
        assertThat(selector.select(List.of(candidate("r1", 0, false, 290)), 300).orElseThrow().evidence())
                .isEqualTo(Map.of("read_event_id", "r1", "read_at", TEN,
                        "shared_values", 290, "child_values", 300, "containment", 290.0 / 300));
        assertThat(selector.select(List.of(candidate("r1", 0, true, 290)), 300).orElseThrow().evidence())
                .isEqualTo(Map.of("read_event_id", "r1", "read_at", TEN));
    }
}
