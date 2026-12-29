package com.datamovement.processor;

import com.datamovement.processor.ingest.InvalidEventException;
import java.sql.SQLException;
import java.util.Set;

/** Tells an outage, which will pass, from a message that can never work. */
public final class Failures {

    /** SQLState classes caused by the data itself: bad value, broken constraint, value too large. */
    private static final Set<String> DATA_ERRORS = Set.of("22", "23", "54");

    private Failures() {}

    /**
     * True for every database error that the message did not cause, including unknown ones. Treating a
     * broken database as a broken message would empty the whole topic into the dead-letter topic.
     */
    public static boolean isOutage(Throwable error) {
        return rootCause(error) instanceof SQLException sql
                && (sql.getSQLState() == null || !DATA_ERRORS.contains(sql.getSQLState().substring(0, 2)));
    }

    public static boolean isInvalidEvent(Throwable error) {
        return rootCause(error) instanceof InvalidEventException;
    }

    /** Names the cause without its message, because database error messages can quote stored values. */
    public static String describe(Throwable error) {
        Throwable cause = rootCause(error);
        String name = cause.getClass().getSimpleName();
        return cause instanceof SQLException sql ? name + " with SQLState " + sql.getSQLState() : name;
    }

    /** The deepest SQLException if there is one, because drivers wrap plain socket errors in it. */
    private static Throwable rootCause(Throwable error) {
        Throwable last = error;
        SQLException sql = null;
        for (Throwable t = error; t != null; t = t.getCause()) {
            last = t;
            if (t instanceof SQLException s) {
                sql = s;
            }
        }
        return sql != null ? sql : last;
    }
}
