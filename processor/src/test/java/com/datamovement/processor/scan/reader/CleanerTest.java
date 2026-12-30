package com.datamovement.processor.scan.reader;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CleanerTest {

    @ParameterizedTest
    @CsvSource({
        "'Mum-\n bai, 2024!', mumbai2024",
        "'ﬁle № ①', fileno1",             // ligature, sign and circled digit
        "'CAFÉ Cafe\u0301', cafécafé",     // the accent as part of the letter, or as a character of its own
        "'ＡＢＣ１２', abc12",               // full-width letters
        "'価格は１００円', 価格は100円",
        "'_a+b=c*', abc",
        "'मुंबई का कार्यालय', मुंबईकाकार्यालय", // the vowel signs stay
        "'☎\uFE0F 98-10', 9810",
        "' ... ', ''",
    })
    void keepsOnlyLettersAndDigits(String text, String clean) {
        assertThat(Cleaner.clean(text)).isEqualTo(clean);
    }

    @ParameterizedTest
    @CsvSource({
        "12.80, 12.8", "12.0, 12", "5.00, 5", "'1,00,000.50', 100000.5", "-3.10, 3.1", "$ 7.00, 7", "₹7.00, 7", "0.0, 0",
        "100, 100", "1.10.0, 1.10.0", "v2.0, v2.0",                  // whole numbers, versions and names stay as they are
        "2024-01-31 00:00:00, 2024-01-31", "2024-01-31T00:00:00.000Z, 2024-01-31", "31/01/2024 00:00, 31/01/2024",
        "2024-01-31 10:00:00, 2024-01-31 10:00:00", "00:00:00, 00:00:00",
    })
    void writesTheSameCellValueInTheSameWay(String cell, String same) {
        assertThat(Cleaner.cleanCell(cell)).isEqualTo(Cleaner.clean(same));
    }

    /** A careless pattern needs days for such a cell. */
    @Test
    void veryLongCellsTakeNoTime() {
        Assertions.assertTimeout(Duration.ofSeconds(5), () -> {
            for (String cell : new String[] {"0." + "0".repeat(3_000_000) + "1", "1,".repeat(1_500_000) + ".x", " 00:00:00." + "0".repeat(3_000_000) + "x"}) {
                Cleaner.cleanCell(cell);
            }
        });
    }
}
