package net.slavus.spaas.upgrade;

import java.time.Duration;

/** Ručno osvježavanje tagova prečesto (ili registry traži pauzu nakon 429): 429 {@code REFRESH_TOO_SOON}. */
public class RefreshTooSoonException extends RuntimeException {

    public static final String CODE = "REFRESH_TOO_SOON";

    private final Duration retryAfter;

    public RefreshTooSoonException(String message, Duration retryAfter) {
        super(message);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
