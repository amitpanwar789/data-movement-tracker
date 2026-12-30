package com.datamovement.processor.scan;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.reader.ContentSink;
import com.datamovement.processor.scan.reader.FileReader;
import com.datamovement.processor.scan.reader.Reason;
import com.datamovement.processor.scan.reader.WorkFolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class FileScannerTest {

    private static final TrackerProperties PROPERTIES = TestData.properties(Path.of("."), Path.of("."));
    private static FileReader reader;
    private static WorkFolder folder;

    /** Waits only one second for the storage. */
    private static final TrackerProperties.Scan IMPATIENT = new TrackerProperties.Scan(0, 5, 1, 30, 256);

    @BeforeAll
    static void start() throws IOException {
        reader = TestData.reader();
        folder = TestData.workFolder();
    }

    private static FileScanner scanner(ObjectStore store, FileReader reader, TrackerProperties.Scan settings) {
        TrackerProperties p = PROPERTIES;
        TrackerProperties properties = new TrackerProperties(p.kafkaTopic(), p.objectsDir(), p.configDir(), p.fingerprintKey(),
                p.contentKey(), false, 0, settings, p.lineage());
        return new FileScanner(store, reader, folder, new Fingerprinter(p), new ContentCoder(p), properties, new SimpleMeterRegistry());
    }

    private static ScanResult scan(ObjectStore store) {
        return scanner(store, reader, PROPERTIES.scan()).scan("s3:1", "b", "any name", "v1", 1);
    }

    private static ScanResult scan(byte[] content) {
        return scan((bucket, key, version) -> new ByteArrayInputStream(content));
    }

    private static ScanResult scanSample(String name) throws IOException {
        return scan(Files.readAllBytes(TestData.FILES.resolve(name)));
    }

    @Test
    void storesHashCountsAndFingerprints() {
        ScanResult result = scan("ABCPE1234F, abcpe1234f, 999999990019".getBytes(UTF_8));

        assertThat(result.status()).isEqualTo(ScanStatus.SCANNED);
        assertThat(result.reason()).isNull();
        assertThat(result.mediaType()).isEqualTo("text/plain");
        // Expected value from: printf 'ABCPE1234F, abcpe1234f, 999999990019' | sha256sum
        assertThat(result.sha256()).isEqualTo("648dcd514262bf0395f05f8ad55e37880874ad423b954c8cc08b79f48c6e526c");
        assertThat(result.findings()).extracting(Finding::dataType).containsExactly(DataType.AADHAAR, DataType.IN_PAN);
        assertThat(result.findings()).extracting(Finding::distinctCount).containsExactly(1, 1);
        assertThat(result.findings().get(1).fingerprints())
                .containsExactly("f6756243ba3d4ebd8f472f4f26448660c1cfba64e7caaf0fe2b169d68be081e9");
        assertThat(result.codes()).as("too short to compare").isEmpty();
    }

    @Test
    void aTableHasCodesForItsTextAndItsRows() throws IOException {
        assertThat(scanSample("customers.xlsx").codes()).extracting(ContentCodes::kind)
                .containsExactly(ContentCodes.Kind.TEXT, ContentCodes.Kind.TABLE);
        assertThat(scanSample("report.docx").codes()).extracting(ContentCodes::kind).containsExactly(ContentCodes.Kind.TEXT);
    }

    @Test
    void aFileWithoutTextStillHasItsHash() throws IOException {
        ScanResult result = scanSample("scan.png");
        assertThat(result.status()).isEqualTo(ScanStatus.HASH_ONLY);
        assertThat(result.reason()).isEqualTo(Reason.NO_TEXT);
        assertThat(result.sha256()).hasSize(64);
        assertThat(result.mediaType()).isEqualTo("image/png");
    }

    /** All empty files have the same hash, which says nothing about where they come from. */
    @Test
    void anEmptyFileHasNoHash() {
        ScanResult result = scan(new byte[0]);
        assertThat(result.status()).isEqualTo(ScanStatus.HASH_ONLY);
        assertThat(result.reason()).isEqualTo(Reason.EMPTY);
        assertThat(result.sha256()).isNull();
    }

    /** A video can have many gigabytes. Its hash is calculated on the way, and it is never stored as a whole. */
    @Test
    void aVeryLargeFileGetsOnlyItsHash() {
        ScanResult largest = scan(new byte[FileScanner.MAX_READ_BYTES]);
        assertThat(largest.reason()).isEqualTo(Reason.NO_TEXT);
        ScanResult larger = scan(new byte[FileScanner.MAX_READ_BYTES + 1]);
        assertThat(larger.reason()).isEqualTo(Reason.TOO_LARGE);
        // Expected value from: head -c 52428801 /dev/zero | sha256sum
        assertThat(larger.sha256()).isEqualTo("50dac11b8750f1398495b580e1f6158fef5ddbdc7f6500e7117c2e12f59c88e9");
    }

    @Test
    void marksAMissingOrBrokenFileAsFailed() {
        assertThat(scan((bucket, key, version) -> {
            throw new FileNotFoundException();
        })).isEqualTo(ScanResult.NOT_FETCHED);
        assertThat(scan((bucket, key, version) -> new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection lost");
            }
        })).isEqualTo(ScanResult.NOT_FETCHED);
    }

    /** One hanging download must not use up the reader, or anything else that the next file needs. */
    @Test
    void givesUpWhenTheStorageHangs() {
        ObjectStore store = (bucket, key, version) -> {
            if (key.equals("hangs")) {
                awaitForEver();
            }
            return new ByteArrayInputStream("fine".getBytes(UTF_8));
        };
        FileScanner scanner = scanner(store, reader, IMPATIENT);
        assertThat(scanner.scan("s3:1", "b", "hangs", "v1", 1)).isEqualTo(ScanResult.NOT_FETCHED);
        assertThat(scanner.scan("s3:2", "b", "works", "v1", 1).status()).isEqualTo(ScanStatus.SCANNED);
    }

    /** A video of 20 GB takes minutes. Every half second a piece arrives, for longer than the scanner waits for one. */
    @Test
    void waitsForALargeFileWhileItArrives() {
        ObjectStore slow = (bucket, key, version) -> new InputStream() {
            private int pieces;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                buffer[offset] = 'x';
                return ++pieces > 5 ? -1 : 1;
            }
        };
        assertThat(scanner(slow, reader, IMPATIENT).scan("s3:1", "b", "video", "v1", 1).status()).isEqualTo(ScanStatus.SCANNED);
    }

    /** Slowness can be the fault of a busy machine, so it is not the last word. */
    @Test
    void aFileThatIsTooSlowIsTriedThreeTimes() throws IOException {
        FileReader hasty = new FileReader(PROPERTIES, TestData.workFolder()) {
            @Override
            public Result read(Path file, ContentSink sink) {
                return new Result(Reason.TOO_SLOW, null);
            }
        };
        FileScanner scanner = scanner((bucket, key, version) -> new ByteArrayInputStream("text".getBytes(UTF_8)), hasty, PROPERTIES.scan());
        String sha256 = scan("text".getBytes(UTF_8)).sha256();
        assertThat(scanner.scan("s3:1", "b", "k", "v1", 1)).isEqualTo(ScanResult.notRead(sha256));
        assertThat(scanner.scan("s3:1", "b", "k", "v1", 2)).isEqualTo(ScanResult.notRead(sha256));
        assertThat(scanner.scan("s3:1", "b", "k", "v1", 3)).isEqualTo(ScanResult.hashOnly(Reason.TOO_SLOW, sha256, null));
    }

    /** It could be the file that stops the whole service each time. */
    @Test
    void aFileThatNeverCameToAnEndIsNotReadAgain() {
        FileScanner scanner = scanner((bucket, key, version) -> new ByteArrayInputStream("text".getBytes(UTF_8)), reader, PROPERTIES.scan());
        assertThat(scanner.scan("s3:1", "b", "k", "v1", 3).status()).isEqualTo(ScanStatus.SCANNED);
        ScanResult fourth = scanner.scan("s3:1", "b", "k", "v1", 4);
        assertThat(fourth.status()).isEqualTo(ScanStatus.HASH_ONLY);
        assertThat(fourth.sha256()).isNotNull();
    }

    @Test
    void findsPersonalDataInAnXmlAttribute() {
        assertThat(scan("<all><c id='1' pan='ABCPE1234F'/></all>".getBytes(UTF_8)).findings()).extracting(Finding::distinctCount).containsExactly(1);
    }

    /** Ignores that it is interrupted, like a read from a disk that does not answer. */
    private static void awaitForEver() {
        while (true) {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                // Go on waiting.
            }
        }
    }

    @Test
    void leavesNoFilesBehind() throws IOException {
        Path parent = Files.createTempDirectory("test-");
        WorkFolder mine = new WorkFolder(parent);
        TrackerProperties p = PROPERTIES;
        for (String sample : List.of("report.docx", "locked.pdf", "missing")) {
            ObjectStore store = (bucket, key, version) -> Files.newInputStream(TestData.FILES.resolve(sample));
            new FileScanner(store, reader, mine, new Fingerprinter(p), new ContentCoder(p), p, new SimpleMeterRegistry()).scan("s3:1", "b", "k", "v1", 1);
        }
        try (Stream<Path> files = Files.walk(parent)) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }
}
