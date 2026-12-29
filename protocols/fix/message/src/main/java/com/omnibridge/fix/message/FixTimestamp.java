package com.omnibridge.fix.message;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * FIX UTCTimestamp values (yyyyMMdd-HH:mm:ss.SSS, UTC) for fields an application sets itself,
 * such as TransactTime(60). {@code Instant.toString()} is ISO-8601, which a counterparty that
 * validates field formats rejects.
 *
 * <p>Allocates; SendingTime on the send path is written by {@link FastTimestampEncoder}.</p>
 */
public final class FixTimestamp {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private FixTimestamp() {
    }

    public static String now() {
        return format(Instant.now());
    }

    public static String format(Instant instant) {
        return FORMAT.format(instant);
    }

    public static String format(long epochMillis) {
        return FORMAT.format(Instant.ofEpochMilli(epochMillis));
    }
}
