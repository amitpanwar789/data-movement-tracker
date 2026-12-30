package com.datamovement.processor.scan.reader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.tika.detect.AutoDetectReader;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.exception.TikaException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.mime.MediaTypeRegistry;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.utils.XMLReaderUtils;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

/**
 * Takes the text and the table rows out of one file. The type is found from the content alone, so
 * renaming a file never changes the result. Runs in the reader process.
 */
final class TextReader {

    /** More text than this is not compared: comparing only the first part would give a wrong share. */
    static final int MAX_CHARS = 10_000_000;
    /** No character needs more than 4 bytes, so this is enough to notice a text that is too long. */
    private static final int MAX_TEXT_BYTES = MAX_CHARS * 4 + 4;
    /** Of everything unpacked from one archive, because a small one can hold terabytes. */
    private static final long MAX_UNPACKED_BYTES = 200_000_000;
    private static final int MAX_DEPTH = 4;

    private static final MediaTypeRegistry TYPES = MediaTypeRegistry.getDefaultRegistry();
    private static final Pattern DOCUMENT = Pattern.compile("application/(pdf|rtf|msword"
            + "|vnd\\.ms-(word|excel|powerpoint)\\b.*"
            + "|vnd\\.openxmlformats-officedocument\\..*"
            + "|vnd\\.oasis\\.opendocument\\.(text|spreadsheet|presentation)\\b.*)");
    private static final Set<String> HTML = Set.of("text/html", "application/xhtml+xml");
    private static final Pattern HTML_PAGE = Pattern.compile("<(!doctype html|html|head|body)\\b", Pattern.CASE_INSENSITIVE);
    private static final Set<String> ARCHIVES = Set.of("application/zip", "application/gzip", "application/x-gtar", "application/x-tar");
    private static final String UNKNOWN = "application/octet-stream";

    private final AutoDetectParser parser = new AutoDetectParser();

    Frames.End read(Path file, ContentSink sink) {
        FileReading reading = new FileReading(sink);
        String type = UNKNOWN;
        Reason reason;
        try (TikaInputStream in = TikaInputStream.get(file)) {
            type = detect(in);
            reason = reading.read(in, type, 0) && reading.hasText ? null : Reason.NO_TEXT;
        } catch (EncryptedDocumentException e) {
            reason = Reason.LOCKED;
        } catch (Exception | StackOverflowError e) {
            reason = Reason.DAMAGED;
        }
        // The libraries wrap our exceptions, or continue after them, so look at the limits themselves.
        return new Frames.End(reading.isTooLarge ? Reason.TOO_LARGE : reason, type);
    }

    private String detect(TikaInputStream in) throws IOException {
        return parser.getDetector().detect(in, new Metadata(), new ParseContext()).getBaseType().toString();
    }

    /** One file with everything in it, such as the files in a zip. */
    private final class FileReading {

        private final ContentSink sink;
        private int parts;
        private long rawChars;
        private long textChars;
        private long cellChars;
        private long unpackedBytes;
        private boolean hasText;
        private boolean isTooLarge;

        FileReading(ContentSink sink) {
            this.sink = sink;
        }

        /** Returns false for a type without text. */
        boolean read(TikaInputStream in, String type, int depth) throws Exception {
            MediaType mediaType = MediaType.parse(type);
            Part part = new Part(++parts);
            if (HTML.contains(type)) {
                // Attributes and comments are not part of the text, but can hold personal data.
                byte[] bytes = in.readNBytes(MAX_TEXT_BYTES);
                String source = decode(bytes);
                source = source == null ? guess(bytes) : source;
                part.raw(source);
                // Data in XML can begin like HTML, for example with <a>.
                if (HTML_PAGE.matcher(source).find() || !readXml(source, part)) {
                    try (TikaInputStream again = TikaInputStream.get(bytes)) {
                        parse(again, part, depth);
                    }
                }
            } else if (DOCUMENT.matcher(type).matches() || ARCHIVES.contains(type)) {
                parse(in, part, depth);
            } else if (mediaType.getType().equals("image")) {
                return false; // SVG images are XML
            } else if (type.startsWith("text/") || type.equals(UNKNOWN) || TYPES.isInstanceOf(mediaType, MediaType.TEXT_PLAIN)
                    || type.equals("application/xml") || TYPES.isInstanceOf(mediaType, MediaType.APPLICATION_XML)) {
                byte[] bytes = in.readNBytes(MAX_TEXT_BYTES);
                String text = decode(bytes);
                if (type.equals(UNKNOWN) && (text == null || !isReadable(text))) {
                    return false;
                }
                readPlain(text == null ? guess(bytes) : text, part);
            } else {
                return false;
            }
            part.finish();
            return true;
        }

        private void parse(TikaInputStream in, Part part, int depth) throws IOException, SAXException, TikaException {
            ParseContext context = new ParseContext();
            // Files inside this one, such as a spreadsheet in a zip or in a Word document, follow the same rules.
            context.set(EmbeddedDocumentExtractor.class, new EmbeddedDocumentExtractor() {
                @Override
                public boolean shouldParseEmbedded(Metadata metadata, ParseContext context) {
                    return depth < MAX_DEPTH;
                }

                @Override
                public void parseEmbedded(TikaInputStream inner, ContentHandler handler, Metadata metadata,
                                          ParseContext context, boolean outputHtml) throws IOException {
                    try (TikaInputStream file = TikaInputStream.get(count(inner))) {
                        read(file, detect(file), depth + 1);
                    } catch (IOException e) {
                        throw e;
                    } catch (Exception e) {
                        // One unreadable part does not make the others unreadable. A limit is noticed at the end.
                    }
                }
            });
            parser.parse(in, new DocumentHandler(part), new Metadata(), context);
        }

        /** Counts the bytes that come out of an archive. */
        private InputStream count(InputStream in) {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    int value = in.read();
                    add(value < 0 ? 0 : 1);
                    return value;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int n = in.read(buffer, offset, length);
                    add(Math.max(0, n));
                    return n;
                }

                private void add(int count) throws IOException {
                    unpackedBytes += count;
                    if (unpackedBytes > MAX_UNPACKED_BYTES) {
                        isTooLarge = true;
                        throw new IOException("The archive holds too much");
                    }
                }
            };
        }

        /** Cleans the content, and stops a file that contains too much of it. Cleaning can make a text longer. */
        private final class Part implements PartSink {

            private final int number;
            private final StringBuilder text = new StringBuilder();

            Part(int number) {
                this.number = number;
            }

            @Override
            public void raw(String piece) {
                // Twice as much, because an HTML file comes as it is written, and as it is seen.
                check((rawChars += piece.length()) / 2);
                hasText = hasText || piece.codePoints().anyMatch(Character::isLetterOrDigit);
                sink.raw(piece);
            }

            @Override
            public void compared(String piece) {
                check((long) text.length() + piece.length());
                text.append(piece);
            }

            @Override
            public void row(List<String> cells) {
                List<String> clean = new ArrayList<>(cells.size());
                for (String cell : cells) {
                    String value = Cleaner.cleanCell(cell);
                    check(cellChars += value.length() + 1); // an empty cell needs memory too
                    clean.add(value);
                }
                sink.row(number, clean);
            }

            void finish() {
                String clean = Cleaner.clean(text.toString());
                check(textChars += clean.length());
                sink.text(number, clean);
            }

            private void check(long chars) {
                if (chars > MAX_CHARS) {
                    isTooLarge = true;
                    throw new IllegalStateException("Too much text");
                }
            }
        }
    }

    /** Tries XML and JSON first. Tika only recognises them if they begin in a certain way. A damaged one is just text. */
    private static void readPlain(String text, PartSink sink) throws Exception {
        sink.raw(text);
        String start = text.stripLeading();
        boolean done = start.startsWith("<") && readXml(text, sink)
                || (start.startsWith("{") || start.startsWith("[")) && readBuffered(sink, buffer -> JsonReader.read(text, buffer));
        if (!done) {
            sink.compared(text);
            DelimitedTables.findRows(text, sink);
        }
    }

    private static boolean readXml(String text, PartSink sink) throws Exception {
        return readBuffered(sink, buffer -> {
            try {
                XMLReaderUtils.parseSAX(new StringReader(text), new XmlHandler(buffer), new ParseContext());
                return true;
            } catch (SAXException e) {
                return false;
            }
        });
    }

    private interface Attempt {
        boolean readInto(PartSink buffer) throws Exception;
    }

    /** Returns false, and passes nothing on, if the attempt fails somewhere in the text. */
    private static boolean readBuffered(PartSink sink, Attempt attempt) throws Exception {
        List<Runnable> found = new ArrayList<>();
        PartSink buffer = new PartSink() {
            @Override
            public void raw(String text) {
                found.add(() -> sink.raw(text));
            }

            @Override
            public void compared(String text) {
                found.add(() -> sink.compared(text));
            }

            @Override
            public void row(List<String> cells) {
                found.add(() -> sink.row(cells));
            }
        };
        if (!attempt.readInto(buffer)) {
            return false;
        }
        found.forEach(Runnable::run);
        return true;
    }

    /** UTF-8 or UTF-16, if the bytes are valid, and otherwise null. */
    private static String decode(byte[] bytes) {
        Charset utf16 = utf16WithoutMark(bytes);
        String text;
        try {
            text = utf16 != null ? new String(bytes, utf16) : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /** For older encodings. Only if nothing else is possible, because a small edit of the file could change the guess. */
    private static String guess(byte[] bytes) throws IOException, TikaException {
        StringBuilder text = new StringBuilder();
        try (AutoDetectReader reader = new AutoDetectReader(new ByteArrayInputStream(bytes))) {
            char[] buffer = new char[8192];
            for (int n = reader.read(buffer); n > 0; n = reader.read(buffer)) {
                text.append(buffer, 0, n);
            }
        }
        return text.toString();
    }

    /** A few zero bytes make a text look like an unknown type. Its content must still be checked. */
    private static boolean isReadable(String text) {
        long unreadable = text.chars().filter(c -> Character.isISOControl(c) && !Character.isWhitespace(c)).count();
        return unreadable < text.length() * 0.1;
    }

    /**
     * UTF-16 should start with a mark. Without it, it can look like valid UTF-8, and would be read as rubbish. But
     * every second byte is then nearly always the same, the number of the alphabet, or zero for spaces and digits.
     * A few zero bytes alone mean nothing. Otherwise somebody could hide the text of a file by adding some.
     */
    private static Charset utf16WithoutMark(byte[] bytes) {
        int[][] counts = new int[2][256]; // of each byte, at even and at odd positions
        for (int i = 0; i < bytes.length; i++) {
            counts[i % 2][bytes[i] & 0xFF]++;
        }
        for (int position = 0; position < 2; position++) {
            int zeros = counts[position][0];
            counts[position][0] = 0;
            int most = Arrays.stream(counts[position]).max().orElse(0);
            if (zeros > 0 && zeros + most >= 0.9 * bytes.length / 2) {
                return position == 0 ? StandardCharsets.UTF_16BE : StandardCharsets.UTF_16LE;
            }
        }
        return null;
    }
}
