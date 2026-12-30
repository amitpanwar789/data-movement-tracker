package com.datamovement.processor.scan.reader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The folder for the files that are being read. If the service crashes, their content stays there, so the next
 * start deletes it. In a container, that start has the same process number as the one before.
 */
@Component
public class WorkFolder {

    private static final String PREFIX = "tracker-";

    private final Path path;

    @Autowired
    WorkFolder() throws IOException {
        this(Path.of(System.getProperty("java.io.tmpdir")));
    }

    public WorkFolder(Path parent) throws IOException {
        long me = ProcessHandle.current().pid();
        try (Stream<Path> folders = Files.list(parent)) {
            for (Path folder : folders.filter(WorkFolder::isWorkFolder).toList()) {
                long owner = Long.parseLong(folder.getFileName().toString().substring(PREFIX.length()));
                if (owner == me || ProcessHandle.of(owner).isEmpty()) {
                    delete(folder);
                }
            }
        }
        path = Files.createDirectory(parent.resolve(PREFIX + me));
    }

    private static boolean isWorkFolder(Path path) {
        return path.getFileName().toString().matches(PREFIX + "\\d{1,18}") && Files.isDirectory(path) && Files.isWritable(path);
    }

    private static void delete(Path folder) throws IOException {
        List<Path> files;
        try (Stream<Path> all = Files.walk(folder)) {
            files = all.sorted(Comparator.reverseOrder()).toList(); // the content of a folder before the folder
        }
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
    }

    Path newFolder(String name) throws IOException {
        return Files.createTempDirectory(path, name);
    }

    public Path newFile() throws IOException {
        return Files.createTempFile(path, "file-", "");
    }
}
