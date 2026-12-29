package com.datamovement.processor;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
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
        @Positive int scanRetrySeconds,
        @PositiveOrZero int linkWorkers,
        @NotNull @Valid Lineage lineage) {

    public record Lineage(
            @Positive int windowHours,
            @Positive int minShared,
            @DecimalMin(value = "0", inclusive = false) @DecimalMax("1") double minContainment) {}

    /** The generated toString would print the secret key. */
    @Override
    public String toString() {
        return "TrackerProperties[configDir=" + configDir + ", objectsDir=" + objectsDir + "]";
    }
}
