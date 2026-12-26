package io.github.almeida96.burnreplay;

import java.time.Instant;

/** One completed UTC minute. A missing bucket is different from a minute with no requests. */
record Bucket(long minute, long requests, long errors) {
    private static final long END = Instant.parse("9999-01-01T00:00:00Z").getEpochSecond() / 60;

    Bucket {
        if (minute < 0 || minute >= END) throw new IllegalArgumentException("Expected a year from 1970 through 9998");
        if (requests < 0 || requests > 1_000_000_000L || errors < 0 || errors > requests) {
            throw new IllegalArgumentException("Expected 0 <= errors <= requests <= 1000000000");
        }
    }
}
