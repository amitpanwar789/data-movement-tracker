package com.datamovement.processor.scan.reader;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkFolderTest {

    @TempDir
    private Path parent;

    private Path leftBehindBy(long process) throws IOException {
        Path folder = Files.createDirectories(parent.resolve("tracker-" + process).resolve("reader-1"));
        return Files.writeString(folder.resolve("file"), "content of a customer's file");
    }

    /** After a crash in a container, the new process has the same number. */
    @Test
    void deletesWhatCrashedServicesLeftBehind() throws IOException {
        long me = ProcessHandle.current().pid();
        Path mine = leftBehindBy(me);
        Path dead = leftBehindBy(999_999_999);
        Path alive = leftBehindBy(ProcessHandle.current().parent().orElseThrow().pid());
        Path other = Files.writeString(parent.resolve("tracker-notes"), "not ours");

        WorkFolder folder = new WorkFolder(parent);

        assertThat(mine).doesNotExist();
        assertThat(dead.getParent().getParent()).doesNotExist();
        assertThat(alive).exists();
        assertThat(other).exists();
        assertThat(folder.newFile()).hasParentRaw(parent.resolve("tracker-" + me));
    }
}
