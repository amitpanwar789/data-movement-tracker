package com.datamovement.processor.scan.reader;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datamovement.processor.TestData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Uses the real reader process. */
class FileReaderTest {

    @TempDir
    private Path dir;
    private static FileReader reader;

    @BeforeAll
    static void start() throws IOException {
        reader = TestData.reader();
    }

    @AfterAll
    static void stop() throws IOException {
        reader.close();
    }

    private static class Collected implements ContentSink {
        final StringBuilder raw = new StringBuilder();
        final Map<Integer, String> texts = new TreeMap<>();
        final List<List<String>> rows = new ArrayList<>();

        @Override
        public void raw(String text) {
            raw.append(text);
        }

        @Override
        public void text(int part, String cleanText) {
            texts.put(part, cleanText);
        }

        @Override
        public void row(int part, List<String> cleanCells) {
            rows.add(cleanCells);
        }

        String clean() {
            return String.join("|", texts.values());
        }
    }

    private static Collected read(Path file, Reason expected) throws Exception {
        Collected content = new Collected();
        assertThat(reader.read(file, content).reason()).isEqualTo(expected);
        return content;
    }

    private Path file(byte[] content) throws IOException {
        return Files.write(dir.resolve("file"), content);
    }

    private Collected readText(String text) throws Exception {
        return read(file(text.getBytes()), null);
    }

    private static byte[] zip(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
            }
        }
        return bytes.toByteArray();
    }

    // ---- Every supported type

    @ParameterizedTest
    @CsvSource({
        "report.txt,  text/plain",
        "report.docx, application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "report.doc,  application/msword",
        "report.odt,  application/vnd.oasis.opendocument.text",
        "report.rtf,  application/rtf",
        "report.html, text/html",
        "report.pdf,  application/pdf",
        "slides.pptx, application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "slides.ppt,  application/vnd.ms-powerpoint",
        "slides.odp,  application/vnd.oasis.opendocument.presentation",
        "slides.pdf,  application/pdf",
    })
    void readsDocuments(String name, String type) throws Exception {
        Collected content = new Collected();
        assertThat(reader.read(TestData.FILES.resolve(name), content)).isEqualTo(new FileReader.Result(null, type));
        assertThat(content.raw.toString().replaceAll("\\s+", " "))
                .contains("Customer data is stored in the Mumbai office", "Questions about this policy go to the security team.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"customers.xlsx", "customers.xls", "customers.ods", "customers.csv", "customers-semicolon.csv",
        "customers.tsv", "customers.csv.gz", "customers.json", "customers.xml"})
    void readsTablesRowByRow(String name) throws Exception {
        Collected content = read(TestData.FILES.resolve(name), null);
        List<String> first = read(TestData.FILES.resolve("customers.csv"), null).rows.getFirst();
        assertThat(first).hasSize(5).startsWith("1").anyMatch(cell -> cell.endsWith("examplecom"));
        assertThat(content.rows).as("without the names of the columns").contains(first).hasSize(60);
        assertThat(content.clean()).contains(String.join("", first));
    }

    @Test
    void readsFilesInsideAnArchive() throws Exception {
        Collected content = read(TestData.FILES.resolve("mixed.zip"), null);
        assertThat(content.raw.toString()).contains("Customer data is stored", "@example.com");
        assertThat(content.rows).hasSize(60);

        byte[] inner = zip(Map.of("a.txt", "deep inside".getBytes()));
        assertThat(read(file(zip(Map.of("inner.zip", inner))), null).raw.toString()).contains("deep inside");
    }

    /** In attributes, comments and tags it is not part of the text, but it is in the file. */
    @ParameterizedTest
    @ValueSource(strings = {"<all><c id='1' pan='ABCPE1234F'/></all>", "<all><!-- ABCPE1234F --><c>x</c></all>", "<?xml version='1.0'?><all><!-- ABCPE1234F --></all>",
        "<html><body><!-- ABCPE1234F --><p title='ABCPE1235F'>Hello</p></body></html>", "{\"ABCPE1234F\": 1}", "<not xml ABCPE1234F"})
    void passesOnEverythingInWhichPersonalDataCanHide(String text) throws Exception {
        assertThat(readText(text).raw.toString()).contains("ABCPE1234F");
    }

    @Test
    void keepsTheFilesInAnArchiveApart() throws Exception {
        Collected content = read(file(zip(new TreeMap<>(Map.of("a.txt", "First file.".getBytes(), "b.txt", "Second file.".getBytes())))), null);
        assertThat(content.texts.values()).contains("firstfile", "secondfile");
    }

    // ---- Types and encodings are found from the content, never from the name

    @ParameterizedTest
    @ValueSource(strings = {"image.jpg", "noextension", "wrong.csv"})
    void theNameMakesNoDifference(String name) throws Exception {
        Path renamed = Files.copy(TestData.FILES.resolve("report.docx"), dir.resolve(name));
        assertThat(read(renamed, null).raw.toString()).isEqualTo(read(TestData.FILES.resolve("report.docx"), null).raw.toString());
    }

    @Test
    void readsOtherEncodings() throws Exception {
        String text = "Die Übergabe der Schlüssel erfolgt in München. Größe und Maße stehen im Anhang.";
        for (Charset charset : List.of(ISO_8859_1, UTF_16)) {
            assertThat(read(file(text.getBytes(charset)), null).raw.toString()).isEqualTo(text);
        }
        assertThat(readText("\uFEFF" + text).raw.toString()).isEqualTo(text);
        String hindi = "ग्राहकों का डेटा मुंबई कार्यालय में रखा जाता है और हर महीने जाँचा जाता है।";
        for (Charset charset : List.of(UTF_8, UTF_16, UTF_16LE, UTF_16BE)) { // the last two have no mark
            assertThat(read(file(hindi.getBytes(charset)), null).raw.toString()).isEqualTo(hindi);
        }
    }

    /** They must not hide the text around them from the search for personal data. */
    @Test
    void someZeroBytesDoNotHideTheText() throws Exception {
        for (String text : List.of("id,value\n\0\nABCPE1234F\n\0", "a\0b\0 ABCPE1234F, ABCPE1235F and ABCPE1236F \0\0", "ABCPE1234F, \0".repeat(50))) {
            assertThat(readText(text).raw.toString()).isEqualTo(text);
        }
    }

    @Test
    void understandsNestedJsonAndJsonLines() throws Exception {
        assertThat(readText("""
                [{"id": 1, "name": "Asha", "address": {"city": "Pune", "zip": null, "street": "MG Road"}, "tags": ["a", "b"]}]
                """).rows).containsExactly(List.of("pune", "mgroad"), List.of("a", "b"), List.of("1", "asha"));
        Collected lines = readText("{\"id\": 1, \"ok\": true}\n{\"id\": 2, \"ok\": false}\n");
        assertThat(lines.rows).containsExactly(List.of("1", "true"), List.of("2", "false"));
        assertThat(lines.clean()).as("each field name only once").isEqualTo("1true2falseidok");
        assertThat(readText("[1, 2, 3").raw.toString()).as("not complete").isEqualTo("[1, 2, 3");
    }

    @Test
    void understandsXmlWithoutItsFirstLine() throws Exception {
        Collected content = readText("<all><c id='7'><name>Asha</name><city>Pune</city></c><c id='8' name='Ravi'/></all>");
        assertThat(content.rows).containsExactly(List.of("7", "asha", "pune"), List.of("8", "ravi", ""));
        assertThat(content.clean()).as("without the tags").isEqualTo("7ashapune8ravi");
        assertThat(readText("<value>not closed, so this is only text").raw.toString()).startsWith("<value>not");
        assertThat(readText("<?xml version='1.0'?><value>ABCPE1234F, and not closed either").raw.toString()).contains("ABCPE1234F");
        String german = "<?xml version='1.0' encoding='ISO-8859-1'?><a><b>München</b><c>Straße</c></a>";
        assertThat(read(file(german.getBytes(ISO_8859_1)), null).rows).containsExactly(List.of("münchen", "straße"));
    }

    @Test
    void understandsXmlThatBeginsLikeHtml() throws Exception {
        Collected content = readText("<a><r><id>7</id><name>Asha</name></r><r><id>8</id><name>Ravi</name></r></a>");
        assertThat(content.rows).containsExactly(List.of("7", "asha"), List.of("8", "ravi"));
        assertThat(readText("<table><tr><td>Name<td>City<tr><td>Asha<td>Pune</table>").rows).as("really HTML").containsExactly(List.of("asha", "pune"));
        assertThat(readText("<html><body><p>" + "word ".repeat(1_800_000) + "</p></body></html>").clean()).as("9 MB").hasSize(4 * 1_800_000);
    }

    @Test
    void ordinaryTextIsNotATable() throws Exception {
        assertThat(readText("Dear Asha,\n\nthe meeting, as discussed, is on Monday, not on Friday.\nBest,\nRavi\n").rows).isEmpty();
        assertThat(readText("[INFO] started\n[WARN] slow, very slow\n[INFO] done\n").rows).isEmpty();
    }

    // ---- Files without text

    @ParameterizedTest
    @CsvSource({"scan.png, NO_TEXT", "scan.pdf, NO_TEXT", "tone.mp3, NO_TEXT", "locked.pdf, LOCKED", "damaged.pdf, DAMAGED"})
    void saysWhyThereIsNoText(String name, Reason reason) throws Exception {
        read(TestData.FILES.resolve(name), reason);
    }

    @Test
    void anUnknownTypeHasNoText() throws Exception {
        read(file(new byte[] {1, 2, 3, 0, 0, 0, 5, 9, 0, 1}), Reason.NO_TEXT);
        read(file(" \n ".getBytes()), Reason.NO_TEXT);
    }

    // ---- Limits

    @Test
    void doesNotCompareAnEndlessText() throws Exception {
        assertThat(readText("x".repeat(TextReader.MAX_CHARS)).raw).hasSize(TextReader.MAX_CHARS);
        read(file("x".repeat(TextReader.MAX_CHARS + 1).getBytes()), Reason.TOO_LARGE);
    }

    /** A few hundred kilobytes that become 300 MB, first as a long text, and then as a PDF that is mostly empty. */
    @ParameterizedTest
    @CsvSource({"some text, a", "%PDF-1.7, '\0'"})
    void stopsUnpackingAZipBomb(String start, char filler) throws Exception {
        byte[] block = String.valueOf(filler).repeat(1_000_000).getBytes();
        Path bomb = dir.resolve("bomb.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(bomb))) {
            zip.putNextEntry(new ZipEntry("bomb"));
            zip.write(start.getBytes());
            for (int i = 0; i < 300; i++) {
                zip.write(block);
            }
        }
        assertThat(bomb).satisfies(file -> assertThat(Files.size(file)).isLessThan(1_000_000));
        read(bomb, Reason.TOO_LARGE);
        assertThat(readText("still working").raw.toString()).isEqualTo("still working");
    }

    /** Each of these signs becomes 18 letters. The main process must not have to hold them. */
    @Test
    void stopsATextThatGrowsWhenItIsCleaned() throws Exception {
        read(file("\uFDFA".repeat(1_000_000).getBytes(UTF_8)), Reason.TOO_LARGE);
        assertThat(readText("still working").raw.toString()).isEqualTo("still working");
    }

    /** Sorting these signs in the way of the Unicode standard would take hours. */
    @Test
    void stopsATextThatCannotBeCleanedInTime() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("reader"));
        try (ReaderProcess impatient = new ReaderProcess(folder, Duration.ofSeconds(3), 256)) {
            assertThat(impatient.read(endless(), new Collected()).reason()).isEqualTo(Reason.TOO_SLOW);
        }
    }

    private Path endless() throws IOException {
        return file(("a" + "\u0300".repeat(1_000_000) + "\u0316".repeat(1_000_000)).getBytes(UTF_8));
    }

    /** For example by the operating system, or because everything is shut down. That is not the fault of the file. */
    @Test
    void anotherReasonForTheEndOfTheProcessIsAnError() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("reader"));
        try (ReaderProcess killed = new ReaderProcess(folder, Duration.ofSeconds(60), 256)) {
            CompletableFuture<Void> killer = CompletableFuture.runAsync(() -> ProcessHandle.current().children()
                    .filter(child -> child.info().commandLine().orElse("").contains(folder.toString()))
                    .forEach(ProcessHandle::destroyForcibly), CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS));
            assertThatThrownBy(() -> killed.read(endless(), new Collected())).isInstanceOf(IOException.class).hasMessageContaining("137");
            killer.join();
            assertThat(killed.read(file("next".getBytes()), new Collected()).reason()).isNull();
        }
    }

    @Test
    void stopsAFileThatTakesTooLongAndGoesOnWithTheNext() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("reader"));
        Files.writeString(folder.resolve("left behind"), "x");
        Path text = file("some text".getBytes());
        try (ReaderProcess slow = new ReaderProcess(folder, Duration.ofMillis(1), 64)) { // it cannot even start in that time
            assertThat(slow.read(text, new Collected()).reason()).isEqualTo(Reason.TOO_SLOW);
            assertThat(slow.read(text, new Collected()).reason()).isEqualTo(Reason.TOO_SLOW);
            assertThat(folder).isEmptyDirectory();
        }
    }

    @Test
    void aFileThatNeedsTooMuchMemoryDoesNotStopTheNext() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("reader"));
        Path large = Files.write(dir.resolve("large"), "0123456789".repeat(900_000).getBytes());
        try (ReaderProcess small = new ReaderProcess(folder, Duration.ofSeconds(20), 20)) {
            assertThat(small.read(large, new Collected()).reason()).isEqualTo(Reason.TOO_LARGE);
            Collected next = new Collected();
            assertThat(small.read(file("next".getBytes()), next).reason()).isNull();
            assertThat(next.raw.toString()).isEqualTo("next");
        }
    }

    /** If the receiver fails, the rest of the answer must not be taken for the answer about the next file. */
    @Test
    void aFailingReceiverDoesNotDisturbTheNextFile() throws Exception {
        ContentSink failing = new Collected() {
            @Override
            public void row(int part, List<String> cleanCells) {
                throw new IllegalStateException("no more");
            }
        };
        assertThatThrownBy(() -> reader.read(TestData.FILES.resolve("customers.csv"), failing)).hasMessage("no more");
        assertThat(readText("next").raw.toString()).isEqualTo("next");
    }
}
