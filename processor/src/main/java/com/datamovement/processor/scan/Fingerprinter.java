package com.datamovement.processor.scan;

import com.datamovement.processor.TrackerProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.SortedSet;
import java.util.TreeSet;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Keyed hash of a value (HLD 4.5). A plain hash could be reversed by trying every possible number. */
@Component
public class Fingerprinter {

    private final SecretKeySpec key;

    public Fingerprinter(TrackerProperties properties) {
        this.key = new SecretKeySpec(properties.fingerprintKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public SortedSet<String> fingerprints(DataType type, Collection<String> normalisedValues) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            SortedSet<String> result = new TreeSet<>();
            for (String value : normalisedValues) {
                byte[] hash = mac.doFinal((type + ":" + value).getBytes(StandardCharsets.UTF_8));
                result.add(HexFormat.of().formatHex(hash));
            }
            return result;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
