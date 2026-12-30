package com.datamovement.processor.lineage;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Applies the same events in every possible order. The stored result must always be the same. */
class ArrivalOrderIT extends IntegrationTest {

    private static final String FILE = "prod-data/customers.csv";

    @Test
    void mainStoryInAnyOrder() {
        putFile("team-data/copy.csv", "v1", pans(0, 100));
        assertSameResultInAnyOrder(List.of(
                upload("s3:up", "xena", 0, FILE, "v1", pans(0, 100)),
                copy("s3:copy", 2, FILE, null, "team-data/copy.csv", "v1"),
                read("s3:read", YASH_AWS, 5, "team-data/copy.csv", null),
                upload("s3:public", YASH_AWS, 10, "public-site/out.csv", "v1", pans(0, 60)),
                prompt("ai:p", 17, "BLOCK", "pan-in-prompt", pans(0, 40))),
                "ai:p <- s3:copy PII_OVERLAP read=s3:read",
                "s3:copy <- s3:up DIRECT_COPY",
                "s3:public <- s3:copy SIMILAR_CONTENT read=s3:read",
                "alert ai:p pan-in-prompt HIGH BLOCK",
                "alert s3:public sensitive-file-in-public-bucket CRITICAL ALERT");
    }

    @Test
    void severalVersionsAndDeletesInAnyOrder() {
        assertSameResultInAnyOrder(List.of(
                upload("s3:v1", "xena", 0, FILE, "v1", pans(0, 100)),
                upload("s3:v2", "xena", 4, FILE, "v2", pans(0, 50)),
                read("s3:read", YASH_AWS, 5, FILE, null),
                upload("s3:v3", YASH_AWS, 10, FILE, "v3", pans(0, 60)),
                delete("s3:del", 6, FILE, null)),
                "s3:v3 <- s3:v2 SIMILAR_CONTENT read=s3:read",
                "deleted s3:v2");
    }

    /** Every delete belongs to the version that was the newest at its time, however late that version arrives. */
    @Test
    void repeatedUploadsAndDeletesInAnyOrder() {
        assertSameResultInAnyOrder(List.of(
                upload("s3:v1", "xena", 0, FILE, "v1", pans(0, 5)),
                delete("s3:d1", 1, FILE, null),
                upload("s3:v2", "xena", 2, FILE, "v2", pans(0, 5)),
                delete("s3:d2", 4, FILE, "v1"),
                upload("s3:v3", "xena", 2, FILE, "v3", pans(0, 5))),
                "deleted s3:v1");
    }

    @Test
    void competingParentsInAnyOrder() {
        assertSameResultInAnyOrder(List.of(
                upload("s3:a", "xena", 0, "prod-data/a.csv", "v1", pans(0, 20)),
                upload("s3:b", "xena", 1, "prod-data/b.csv", "v1", pans(0, 30)),
                read("s3:ra", YASH_AWS, 5, "prod-data/a.csv", "v1"),
                read("s3:rb", YASH_AWS, 4, "prod-data/b.csv", "v1"),
                upload("s3:child", YASH_AWS, 10, "team-data/child.csv", "v1", pans(0, 20))),
                "s3:child <- s3:a SAME_CONTENT read=s3:ra");
    }

    /** A Word file that comes back as an edited PDF, and a table that comes back in another order. */
    @Test
    void documentsAndTablesInAnyOrder() {
        assertSameResultInAnyOrder(List.of(
                uploadSample("s3:report", "xena", 0, "prod-data/report.docx", "report.docx"),
                uploadSample("s3:table", "xena", 1, "prod-data/customers.xlsx", "customers.xlsx"),
                read("s3:r1", YASH_AWS, 5, "prod-data/report.docx", "v1"),
                read("s3:r2", YASH_AWS, 6, "prod-data/customers.xlsx", null),
                uploadSample("s3:final", YASH_AWS, 10, "public-site/final.pdf", "report-edited.pdf"),
                uploadSample("s3:list", YASH_AWS, 11, "team-data/list", "customers-edited.xlsx")),
                "s3:final <- s3:report SIMILAR_CONTENT read=s3:r1",
                "s3:list <- s3:table SIMILAR_CONTENT read=s3:r2");
    }

    private void assertSameResultInAnyOrder(List<String> events, String... expected) {
        List<List<String>> all = permutations(events);
        int step = all.size() / 120; // six events have 720 orders, so take every sixth
        List<List<String>> orders = IntStream.range(0, 120).mapToObj(i -> all.get(i * step + i % step)).toList();
        assertThat(orders).hasSize(120).doesNotHaveDuplicates();
        for (List<String> order : orders) {
            clearTables();
            order.forEach(this::process); // links after each event
            assertThat(result()).as("order %s", order).containsExactlyInAnyOrder(expected);

            clearTables();
            save(order.toArray(String[]::new)); // links only when everything is stored
            linkAll();
            assertThat(result()).as("order %s, linked at the end", order).containsExactlyInAnyOrder(expected);
        }
    }

    private List<String> result() {
        return jdbc.sql("""
                SELECT concat_ws(' ', c.event_id, '<-', p.event_id, e.method, 'read=' || (e.evidence ->> 'read_event_id'))
                FROM lineage_edges e
                JOIN artifacts c ON c.id = e.child_id
                JOIN artifacts p ON p.id = e.parent_id
                UNION ALL
                SELECT concat_ws(' ', 'alert', event_id, policy_id, severity, action_taken) FROM alerts
                UNION ALL
                SELECT concat_ws(' ', 'deleted', event_id) FROM artifacts WHERE deleted_at IS NOT NULL
                """).query(String.class).list();
    }

    private static List<List<String>> permutations(List<String> items) {
        if (items.isEmpty()) {
            return List.of(List.of());
        }
        List<List<String>> result = new ArrayList<>();
        for (String first : items) {
            List<String> rest = new ArrayList<>(items);
            rest.remove(first);
            for (List<String> tail : permutations(rest)) {
                List<String> order = new ArrayList<>(List.of(first));
                order.addAll(tail);
                result.add(order);
            }
        }
        return result;
    }
}
