package com.datamovement.processor;

import com.datamovement.processor.TrackerProperties.Lineage;
import com.datamovement.processor.TrackerProperties.Scan;
import com.datamovement.processor.scan.reader.FileReader;
import com.datamovement.processor.scan.reader.WorkFolder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

/** Generated values and settings shared by the tests. */
public final class TestData {

    public static final Path CONTRACTS = Path.of("../contracts");
    public static final String KEY = "poc-test-key";
    public static final String CONTENT_KEY = "a-content-key-only-for-the-tests";
    /** Sample files. See make.py there. */
    public static final Path FILES = Path.of("src/test/resources/files");

    private TestData() {}

    /** A real reader process, with a folder of its own. */
    public static FileReader reader() throws IOException {
        return new FileReader(properties(Path.of("."), Path.of(".")), workFolder());
    }

    public static WorkFolder workFolder() throws IOException {
        return new WorkFolder(Files.createTempDirectory("test-"));
    }

    /** Distinct valid PANs numbered from (inclusive) to to (exclusive). */
    public static List<String> pans(int from, int to) {
        return IntStream.range(from, to).mapToObj("ABCPE%04dF"::formatted).toList();
    }

    public static TrackerProperties properties(Path objectsDir, Path configDir) {
        return new TrackerProperties("activity.v1", objectsDir.toString(), configDir.toString(), KEY, CONTENT_KEY,
                false, 0, new Scan(0, 5, 10, 30, 256), new Lineage(24, 10, 0.5));
    }
}
