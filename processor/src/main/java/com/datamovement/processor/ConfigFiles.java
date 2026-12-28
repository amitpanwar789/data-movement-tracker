package com.datamovement.processor;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** Reads the YAML files in CONFIG_DIR. Unknown, duplicate or missing keys are errors. */
@Component
public class ConfigFiles {

    private static final YAMLMapper YAML = YAMLMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private final Path dir;

    public ConfigFiles(TrackerProperties properties) {
        this.dir = Path.of(properties.configDir());
    }

    public <T> T read(String fileName, Class<T> type) {
        Path file = dir.resolve(fileName);
        try {
            T value = YAML.readValue(Files.readAllBytes(file), type);
            if (value == null) {
                throw new IllegalArgumentException("file is empty");
            }
            return value;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid config file " + file + ": " + e.getMessage(), e);
        }
    }
}
