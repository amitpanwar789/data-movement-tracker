package com.datamovement.processor.scan;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FileScannerTest {

    private final Fingerprinter fingerprinter = new Fingerprinter(TestData.properties(Path.of("."), Path.of(".")));

    private ScanResult scan(String key, ObjectStore store) {
        return new FileScanner(store, fingerprinter, new SimpleMeterRegistry()).scan("s3:1", "b", key, "v1");
    }

    private static ObjectStore containing(byte[] content) {
        return (bucket, key, version) -> new ByteArrayInputStream(content);
    }

    @Test
    void storesHashCountsAndFingerprints() {
        byte[] content = "ABCPE1234F, abcpe1234f, 999999990019".getBytes(StandardCharsets.UTF_8);

        ScanResult result = scan("a.csv", containing(content));

        assertThat(result.status()).isEqualTo(ScanStatus.SCANNED);
        // Expected value from: printf 'ABCPE1234F, abcpe1234f, 999999990019' | sha256sum
        assertThat(result.sha256()).isEqualTo("648dcd514262bf0395f05f8ad55e37880874ad423b954c8cc08b79f48c6e526c");
        assertThat(result.findings()).extracting(Finding::dataType).containsExactly(DataType.AADHAAR, DataType.IN_PAN);
        assertThat(result.findings()).extracting(Finding::distinctCount).containsExactly(1, 1);
        assertThat(result.findings().get(1).fingerprints())
                .containsExactly("f6756243ba3d4ebd8f472f4f26448660c1cfba64e7caaf0fe2b169d68be081e9");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.txt", "a.JSON", "folder.x/a.csv"})
    void scansSupportedExtensions(String key) {
        assertThat(scan(key, containing(new byte[0])).status()).isEqualTo(ScanStatus.SCANNED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.pdf", "a.csv.gz", "noextension", "folder.csv/a"})
    void skipsOtherExtensionsWithoutFetching(String key) {
        ObjectStore store = (bucket, k, version) -> {
            throw new AssertionError("must not fetch");
        };
        assertThat(scan(key, store)).isEqualTo(new ScanResult(ScanStatus.SKIPPED, null, List.of()));
    }

    @Test
    void marksAMissingFileAsFailed() {
        ObjectStore store = (bucket, key, version) -> {
            throw new FileNotFoundException();
        };
        assertThat(scan("a.csv", store).status()).isEqualTo(ScanStatus.FAILED);
    }

    @Test
    void scansAFileOfExactlyTheLimit() {
        assertThat(scan("a.csv", containing(new byte[FileScanner.MAX_BYTES])).status()).isEqualTo(ScanStatus.SCANNED);
    }

    @Test
    void stopsReadingAnEndlessFileJustPastTheLimit() {
        AtomicLong bytesRead = new AtomicLong();
        InputStream endless = new InputStream() {
            @Override
            public int read() throws IOException {
                bytesRead.incrementAndGet();
                return 'x';
            }
        };
        assertThat(scan("a.csv", (bucket, key, version) -> endless).status()).isEqualTo(ScanStatus.SKIPPED);
        assertThat(bytesRead.get()).isEqualTo(FileScanner.MAX_BYTES + 1L);
    }
}
