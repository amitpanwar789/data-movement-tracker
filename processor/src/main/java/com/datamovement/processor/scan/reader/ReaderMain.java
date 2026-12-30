package com.datamovement.processor.scan.reader;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.FileDescriptor;
import java.nio.file.Path;

/**
 * The reader process. It gets the path of one file at a time on its input, and answers with the content of
 * that file. {@link ReaderProcess} starts it, and stops it when it takes too long. If the service is gone, it ends
 * by itself, also in the middle of a file.
 */
final class ReaderMain {

    private ReaderMain() {}

    public static void main(String[] args) throws Exception {
        ProcessHandle.current().parent().ifPresent(service -> service.onExit().thenRun(() -> Runtime.getRuntime().halt(1)));
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out)));
        System.setOut(System.err); // a library that prints something must not disturb the answers
        TextReader reader = new TextReader();
        while (true) {
            String path = in.readUTF(); // ends the process with an EOFException when the service is gone
            Frames.writeEnd(out, reader.read(Path.of(path), Frames.sinkTo(out)));
        }
    }
}
