package ru.clearbarn.logbuilder.directory;

import java.time.Duration;

/** Deliberately excludes response bodies, credentials, cursors and request URLs. */
public class DirectoryException extends RuntimeException {
    private final int status;
    private final Duration retryAfter;

    DirectoryException(int status, Duration retryAfter) {
        super("Directory API request failed (HTTP " + status + ")");
        this.status = status;
        this.retryAfter = retryAfter;
    }

    DirectoryException(String message) {
        super(message);
        this.status = 0;
        this.retryAfter = Duration.ZERO;
    }

    int status() { return status; }
    Duration retryAfter() { return retryAfter; }
}
