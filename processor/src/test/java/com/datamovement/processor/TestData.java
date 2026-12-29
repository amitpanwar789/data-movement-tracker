package com.datamovement.processor;

import com.datamovement.processor.TrackerProperties.Lineage;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

/** Generated values and settings shared by the tests. */
public final class TestData {

    public static final Path CONTRACTS = Path.of("../contracts");
    public static final String KEY = "poc-test-key";

    private TestData() {}

    /** Distinct valid PANs numbered from (inclusive) to to (exclusive). */
    public static List<String> pans(int from, int to) {
        return IntStream.range(from, to).mapToObj("ABCPE%04dF"::formatted).toList();
    }

    public static TrackerProperties properties(Path objectsDir, Path configDir) {
        return new TrackerProperties("activity.v1", objectsDir.toString(), configDir.toString(), KEY, 5, 0, new Lineage(24, 10, 0.5));
    }
}
