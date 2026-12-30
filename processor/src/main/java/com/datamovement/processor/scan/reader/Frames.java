package com.datamovement.processor.scan.reader;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** What the reader process writes to its output: any number of raw texts, texts and rows, and then one end. */
final class Frames {

    private static final byte RAW = 'W';
    private static final byte TEXT = 'T';
    private static final byte ROW = 'R';
    private static final byte END = 'E';

    /** The reason is null if the text was read. */
    record End(Reason reason, String mediaType) {}

    private Frames() {}

    static ContentSink sinkTo(DataOutputStream out) {
        return new ContentSink() {
            @Override
            public void raw(String text) {
                write(() -> {
                    out.writeByte(RAW);
                    writeString(out, text);
                });
            }

            @Override
            public void text(int part, String cleanText) {
                write(() -> {
                    out.writeByte(TEXT);
                    out.writeInt(part);
                    writeString(out, cleanText);
                });
            }

            @Override
            public void row(int part, List<String> cleanCells) {
                write(() -> {
                    out.writeByte(ROW);
                    out.writeInt(part);
                    out.writeInt(cleanCells.size());
                    for (String cell : cleanCells) {
                        writeString(out, cell);
                    }
                });
            }
        };
    }

    static void writeEnd(DataOutputStream out, End end) throws IOException {
        out.writeByte(END);
        writeString(out, end.reason() == null ? "" : end.reason().name());
        writeString(out, end.mediaType());
        out.flush();
    }

    /** Passes everything on to the sink until the end of the file. */
    static End copyTo(ContentSink sink, DataInputStream in) throws IOException {
        while (true) {
            byte type = in.readByte();
            switch (type) {
                case RAW -> sink.raw(readString(in));
                case TEXT -> sink.text(in.readInt(), readString(in));
                case ROW -> {
                    int part = in.readInt();
                    int size = in.readInt();
                    List<String> cells = new ArrayList<>();
                    for (int i = 0; i < size; i++) {
                        cells.add(readString(in));
                    }
                    sink.row(part, cells);
                }
                case END -> {
                    String reason = readString(in);
                    return new End(reason.isEmpty() ? null : Reason.valueOf(reason), readString(in));
                }
                default -> throw new IOException("Unexpected answer from the reader process");
            }
        }
    }

    // DataOutputStream.writeUTF allows only 64 KB.
    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > TextReader.MAX_CHARS * 4L) {
            throw new IOException("Unexpected answer from the reader process");
        }
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    private interface Write {
        void run() throws IOException;
    }

    private static void write(Write write) {
        try {
            write.run();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
