package com.datamovement.processor.scan.reader;

import com.datamovement.processor.TrackerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.springframework.stereotype.Component;

/** Reads text and tables from files, with one reader process for each scan worker. */
@Component
public class FileReader {

    /** The reason is null if the text was read. The type is null if the reader did not get that far. */
    public record Result(Reason reason, String mediaType) {}

    private final BlockingQueue<ReaderProcess> idle = new LinkedBlockingQueue<>();
    private final List<ReaderProcess> all;
    private final WorkFolder folder;

    public FileReader(TrackerProperties properties, WorkFolder folder) throws IOException {
        this.folder = folder;
        for (int i = 0; i < Math.max(1, properties.scan().workers()); i++) {
            idle.add(new ReaderProcess(folder.newFolder("reader-"),
                    Duration.ofSeconds(properties.scan().readSeconds()), properties.scan().memoryMb()));
        }
        all = List.copyOf(idle);
    }

    /** Stops the service at startup if no file can be read at all, for example because of a wrong class path. */
    @PostConstruct
    void check() throws IOException, InterruptedException {
        Path file = Files.writeString(folder.newFile(), "ready");
        StringBuilder text = new StringBuilder();
        Result result = read(file, new ContentSink() {
            @Override
            public void raw(String piece) {
                text.append(piece);
            }

            @Override
            public void text(int part, String cleanText) {}

            @Override
            public void row(int part, List<String> cleanCells) {}
        });
        Files.delete(file);
        if (!text.toString().equals("ready")) {
            throw new IllegalStateException("The reader process does not work: " + result);
        }
    }

    /**
     * If this gives a reason, the sink may still have received a part of the content, which must not be used.
     * Throws an exception if the reader process was stopped by somebody else. Then the file can be tried again.
     */
    public Result read(Path file, ContentSink sink) throws IOException, InterruptedException {
        ReaderProcess reader = idle.take();
        try {
            Frames.End end = reader.read(file, sink);
            return new Result(end.reason(), end.mediaType());
        } finally {
            idle.add(reader);
        }
    }

    @PreDestroy
    void close() throws IOException {
        for (ReaderProcess reader : all) {
            reader.close();
        }
    }
}
