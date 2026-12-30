package com.datamovement.processor.scan.reader;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Reads files in a separate Java process, because files come from anybody. A broken or malicious one can
 * use up all memory or never finish, and a thread cannot be stopped from outside. A process can. It also
 * gets none of our environment variables, so it does not know any password or key.
 *
 * <p>The process starts with the first file and is used again for the next one. Not for several threads at once.
 */
final class ReaderProcess implements AutoCloseable {

    /** What Java returns with -XX:+ExitOnOutOfMemoryError. */
    private static final int OUT_OF_MEMORY = 3;

    private final Path folder;
    private final Duration timeLimit;
    private final int memoryMb;
    private Process process;
    private DataInputStream answers;
    private DataOutputStream requests;

    /** The process keeps its temporary files in this folder. They are deleted when it has to be stopped. */
    ReaderProcess(Path folder, Duration timeLimit, int memoryMb) {
        this.folder = folder;
        this.timeLimit = timeLimit;
        this.memoryMb = memoryMb;
    }

    /** Throws an exception if the process was stopped by somebody else. Then the file can be tried again. */
    Frames.End read(Path file, ContentSink sink) throws IOException {
        if (process == null || !process.isAlive()) {
            start();
        }
        Process reader = process;
        AtomicBoolean finished = new AtomicBoolean(); // whoever sets it first decides: the answer or the limit
        Executor later = CompletableFuture.delayedExecutor(timeLimit.toMillis(), TimeUnit.MILLISECONDS);
        CompletableFuture<Void> limit = CompletableFuture.runAsync(() -> {
            if (finished.compareAndSet(false, true)) {
                reader.destroyForcibly(); // the read below then fails at once
            }
        }, later);
        try {
            requests.writeUTF(file.toString());
            requests.flush();
            Frames.End end = Frames.copyTo(sink, answers);
            if (!finished.compareAndSet(false, true)) {
                close(); // the answer came at the last moment, but the process is being stopped
            }
            return end;
        } catch (IOException e) {
            boolean tooSlow = !finished.compareAndSet(false, true);
            int exitCode = stop(Duration.ofSeconds(1));
            if (!tooSlow && exitCode != OUT_OF_MEMORY) {
                throw new IOException("The reader process ended with code " + exitCode); // killed, so not the fault of the file
            }
            return new Frames.End(tooSlow ? Reason.TOO_SLOW : Reason.TOO_LARGE, null);
        } catch (RuntimeException e) {
            close(); // the rest of the answer is still in the pipe
            throw e;
        } finally {
            limit.cancel(false);
        }
    }

    private void start() throws IOException {
        close();
        ProcessBuilder builder = new ProcessBuilder(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + memoryMb + "m", "-XX:+ExitOnOutOfMemoryError", "-XX:+UseSerialGC",
                "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + folder,
                "-cp", System.getProperty("java.class.path"), ReaderMain.class.getName()));
        builder.environment().clear();
        // Libraries write parts of a damaged file into their warnings, so these must not reach our logs.
        builder.redirectError(Redirect.DISCARD);
        process = builder.start();
        answers = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        requests = new DataOutputStream(process.getOutputStream());
    }

    @Override
    public void close() throws IOException {
        if (process != null) {
            stop(Duration.ZERO);
        }
    }

    /**
     * Stops the process and deletes what it left behind. The next file starts a new one. Returns the exit code,
     * which tells the reason only if the process is given the time to end by itself.
     */
    private int stop(Duration grace) throws IOException {
        process.onExit().completeOnTimeout(null, grace.toMillis(), TimeUnit.MILLISECONDS).join();
        int exitCode = process.destroyForcibly().onExit().join().exitValue();
        process = null;
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
        return exitCode;
    }
}
