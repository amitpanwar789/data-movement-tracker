package com.datamovement.processor.ingest;

/** The message can never be processed. Carries no detail, because parser errors can quote the content. */
public class InvalidEventException extends Exception {}
