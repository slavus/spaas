package net.slavus.spaas.metrics;

import java.time.Duration;

/** Raspon grafova: do 24 h iz sirovih točaka (15 s), dulji iz petominutnih prosjeka. */
public enum Range {
    H1("1h", Duration.ofHours(1)),
    H24("24h", Duration.ofHours(24)),
    D7("7d", Duration.ofDays(7)),
    D30("30d", Duration.ofDays(30)),
    D90("90d", Duration.ofDays(90));

    /** Neispravan raspon; REST sloj ({@code api.ErrorMapper}) ga vraća kao 400 {@code RANGE_INVALID}. */
    public static final class InvalidException extends RuntimeException {
        public static final String CODE = "RANGE_INVALID";

        InvalidException(String value) {
            super("Raspon mora biti 1h, 24h, 7d, 30d ili 90d, a ne „"
                    + (value == null ? "" : value.length() > 20 ? value.substring(0, 20) + "…" : value) + "“");
        }
    }

    private final String text;
    private final Duration length;

    Range(String text, Duration length) {
        this.text = text;
        this.length = length;
    }

    public Duration length() {
        return length;
    }

    /** Oblik iz upita ({@code 24h}). */
    public String text() {
        return text;
    }

    /** {@code 1h}, {@code 24h}, {@code 7d}, {@code 30d} ili {@code 90d}; ostalo je {@link InvalidException}. */
    public static Range parse(String s) {
        for (Range r : values()) {
            if (r.text.equals(s)) {
                return r;
            }
        }
        throw new InvalidException(s);
    }
}
