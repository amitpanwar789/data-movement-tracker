package com.datamovement.processor.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;

import com.datamovement.processor.TestData;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FolderObjectStoreTest {

    @TempDir
    Path temp;
    private FolderObjectStore store;

    @BeforeEach
    void setUp() throws IOException {
        write("root/data/a.csv/v1", "one");
        write("root/data/2027/jan/a.csv/v1", "nested");
        write("root/other/x.csv/v1", "other bucket");
        write("outside/x.csv/v1", "secret");
        store = new FolderObjectStore(TestData.properties(temp.resolve("root"), temp));
    }

    private void write(String path, String content) throws IOException {
        Path file = temp.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private String read(String bucket, String key, String version) throws IOException {
        try (InputStream in = store.open(bucket, key, version)) {
            return new String(in.readAllBytes());
        }
    }

    @Test
    void readsTheExactVersionAndKeysWithSlashes() throws IOException {
        assertThat(read("data", "a.csv", "v1")).isEqualTo("one");
        assertThat(read("data", "2027/jan/a.csv", "v1")).isEqualTo("nested");
    }

    /** Every one of these paths leads to a file that exists, so only the guard can reject it. */
    @ParameterizedTest
    @CsvSource({
        "data, ../../outside/x.csv, v1",
        "data, ../other/x.csv, v1",
        "data, 2027/../a.csv, v1",
        ".., outside/x.csv, v1",
        "data, a.csv, ../../../outside/x.csv/v1",
    })
    void rejectsPathsThatClimbOut(String bucket, String key, String version) {
        assertThat(temp.resolve("root").resolve(bucket).resolve(key).resolve(version)).exists();
        assertThatIOException().isThrownBy(() -> read(bucket, key, version)).withMessageContaining("outside");
    }

    @Test
    void rejectsSymlinks() throws IOException {
        Files.createSymbolicLink(temp.resolve("root/data/link.csv"), temp.resolve("outside/x.csv"));
        Files.createDirectories(temp.resolve("root/data/b.csv"));
        Files.createSymbolicLink(temp.resolve("root/data/b.csv/v1"), temp.resolve("outside/x.csv/v1"));

        assertThatIOException().isThrownBy(() -> read("data", "link.csv", "v1")).withMessageContaining("outside");
        assertThatIOException().isThrownBy(() -> read("data", "b.csv", "v1")).withMessageContaining("outside");
    }

    @Test
    void treatsAnAbsoluteKeyAsRelativeToTheBucket() {
        assertThatIOException().isThrownBy(() -> read("data", temp.resolve("outside/x.csv").toString(), "v1"));
    }

    @Test
    void reportsMissingFilesAndInvalidNamesAsIoErrors() {
        assertThatIOException().isThrownBy(() -> read("data", "missing.csv", "v1"));
        assertThatIOException().isThrownBy(() -> read("data", "a\0.csv", "v1"));
    }
}
