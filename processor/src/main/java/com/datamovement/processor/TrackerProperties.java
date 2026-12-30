package com.datamovement.processor;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Settings from environment variables. An invalid value stops the service at startup. Folders are
 * strings because Spring would look for a relative Path inside the web application.
 */
@Validated
@ConfigurationProperties("tracker")
public record TrackerProperties(
        @NotBlank String kafkaTopic,
        @NotBlank String objectsDir,
        @NotBlank String configDir,
        @NotBlank(message = "FINGERPRINT_KEY is required") String fingerprintKey,
        @NotNull @Size(min = 32, message = "CONTENT_KEY needs at least 32 characters") String contentKey,
        boolean allowDemoKeys,
        @PositiveOrZero int linkWorkers,
        @NotNull @Valid Scan scan,
        @NotNull @Valid Lineage lineage) {

    /**
     * How files are read. The first wait before another attempt is retrySeconds. Each worker has its own reader
     * process, which may use memoryMb.
     */
    public record Scan(
            @PositiveOrZero int workers,
            @Positive int retrySeconds,
            @Positive int fetchSeconds,
            @Positive int readSeconds,
            @Min(64) int memoryMb) {}

    /** The last two are only about personal data. How similar two texts must be is fixed in the code. */
    public record Lineage(
            @Positive int windowHours,
            @Positive int minShared,
            @DecimalMin(value = "0", inclusive = false) @DecimalMax("1") double minContainment) {}

    /** The demo keys are public, so whoever has the codes could use them. */
    @AssertTrue(message = "The demo keys are public. Set FINGERPRINT_KEY and CONTENT_KEY to random secrets")
    boolean isKeySecret() {
        return allowDemoKeys || !(isDemoKey(fingerprintKey) || isDemoKey(contentKey));
    }

    private static boolean isDemoKey(String key) {
        return key != null && key.startsWith("local-demo-");
    }

    /** The generated toString would print the secret keys. */
    @Override
    public String toString() {
        return "TrackerProperties[configDir=" + configDir + ", objectsDir=" + objectsDir + "]";
    }
}
