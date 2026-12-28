package com.datamovement.processor.scan;

import java.util.Set;

/** What was found for one data type. Holds fingerprints, never the raw values. */
public record Finding(DataType dataType, int distinctCount, Set<String> fingerprints) {}
