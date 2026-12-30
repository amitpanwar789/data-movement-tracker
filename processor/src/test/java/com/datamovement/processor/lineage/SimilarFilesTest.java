package com.datamovement.processor.lineage;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.lineage.ParentLink.Confidence;
import com.datamovement.processor.scan.ContentCoder;
import com.datamovement.processor.scan.ContentCodes;
import com.datamovement.processor.scan.reader.FileReader;
import java.io.IOException;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The whole way from two real files to the decision, for the changes that docs/scope.md promises to recognise. */
class SimilarFilesTest {

    private static final TrackerProperties PROPERTIES = TestData.properties(Path.of("."), Path.of("."));
    private static final Map<String, List<ContentCodes>> CODES = new HashMap<>();
    private static FileReader reader;

    @BeforeAll
    static void start() throws IOException {
        reader = TestData.reader();
    }

    @AfterAll
    static void stop() {
        CODES.clear();
    }

    private static List<ContentCodes> codesOf(String file) {
        return CODES.computeIfAbsent(file, name -> {
            ContentCoder.Content content = new ContentCoder(PROPERTIES).newContent();
            try {
                assertThat(reader.read(TestData.FILES.resolve(name), content).reason()).isNull();
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return content.codes();
        });
    }

    private static Confidence decide(String oldFile, String newFile) {
        List<Overlap> overlaps = codesOf(newFile).stream().flatMap(newer -> codesOf(oldFile).stream()
                .filter(older -> Overlap.isComparable(newer, older)).map(older -> Overlap.between(newer, older))).toList();
        Candidate candidate = new Candidate(UUID.randomUUID(), "read", OffsetDateTime.parse("2027-01-04T10:00:00Z"), false, 0, overlaps);
        return new ParentSelector(PROPERTIES).select(List.of(candidate), 0).map(ParentLink::confidence).orElse(null);
    }

    @ParameterizedTest(name = "{0} saved as {1}")
    @CsvSource({
        "report.docx, report.pdf", "report.docx, report.doc", "report.docx, report.odt", "report.docx, report.rtf",
        "report.docx, report.html", "report.docx, report.txt", "report.pdf, report.docx", "report.doc, report.pdf",
        "slides.pptx, slides.pdf", "slides.pptx, slides.ppt",
        "customers.xlsx, customers.csv", "customers.xlsx, customers-semicolon.csv", "customers.xlsx, customers.tsv",
        "customers.xlsx, customers.xls", "customers.xlsx, customers.ods", "customers.xlsx, customers.pdf",
        "customers.xlsx, customers.csv.gz", "customers.csv, customers.json", "customers.json, customers.xml",
        "customers.xml, customers.xlsx",
    })
    void anotherFormatIsTheSameContent(String oldFile, String newFile) {
        assertThat(decide(oldFile, newFile)).isEqualTo(Confidence.HIGH);
    }

    @ParameterizedTest(name = "{0} changed to {1}")
    @CsvSource({
        "report.docx, report-edited.docx, PROBABLE",
        "report.docx, report-edited.pdf, PROBABLE",         // edited and exported
        "report.docx, slides.pptx, PROBABLE",               // the text was copied into slides
        "customers.xlsx, customers-edited.xlsx, PROBABLE",  // see make.py for the edits
        "customers.csv, customers-edited.xlsx, PROBABLE",
        "report.docx, mixed.zip, PROBABLE",                 // the zip also holds other files
        "customers.csv, mixed.zip, PROBABLE",
    })
    void anEditedFileIsRecognised(String oldFile, String newFile, Confidence expected) {
        assertThat(decide(oldFile, newFile)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} and {1}")
    @CsvSource({"report.docx, other.docx", "customers.xlsx, customers-other.xlsx", "customers.csv, report.txt", "report.pdf, customers.pdf"})
    void unrelatedFilesAreNot(String oldFile, String newFile) {
        assertThat(decide(oldFile, newFile)).isNull();
        assertThat(decide(newFile, oldFile)).isNull();
    }
}
