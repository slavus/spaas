package net.slavus.spaas.osupdate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Politika restarta nakon ažuriranja OS-a (spec 13):
 * <ul>
 *   <li>{@code if-needed}: restart samo ako ga sustav traži ({@code needs-restarting -r} na RHEL obitelji,
 *       {@code /var/run/reboot-required} na Debianu)</li>
 *   <li>{@code never}: nikad; ako restart treba, posao to javlja (pažnja "treba restart" ostaje)</li>
 *   <li>{@code window}: kao {@code if-needed}, ali samo u prozoru noda ({@code nodes/<n>.yml updates.window}, npr.
 *       {@code "Sun 03:00-05:00"}, UTC). Prozor se odabire pri pokretanju posla (prvi koji još nije završio).
 *       Nadogradnja ide odmah, a restart je plan u SQLiteu ({@code NodeUpdateJob}) koji zakazivač pokreće na
 *       početku prozora (i nakon restarta kontrolera); ako je prozor istekao prije restarta, restart se preskače i
 *       javlja (pažnja noda i audit).</li>
 * </ul>
 */
public enum RebootPolicy {
    IF_NEEDED,
    NEVER,
    WINDOW;

    @JsonValue
    public String value() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** {@code if-needed}, {@code never} ili {@code window}; null je null (zadano odlučuje pozivatelj). */
    @JsonCreator
    public static RebootPolicy parse(String s) {
        if (s == null || s.isBlank()) return null;
        for (RebootPolicy p : values()) {
            if (p.value().equals(s.strip())) return p;
        }
        throw new IllegalArgumentException("Politika restarta mora biti if-needed, never ili window: " + s);
    }

    /**
     * Tjedni prozor u UTC: dan i vrijeme početka i kraja. Kraj jednak ili raniji od početka znači da prozor prelazi
     * ponoć (npr. {@code "Sat 23:00-01:00"}).
     */
    public record Window(DayOfWeek day, LocalTime start, LocalTime end) {

        private static final Pattern FORMAT = Pattern.compile(
                "(Mon|Tue|Wed|Thu|Fri|Sat|Sun) ([01]\\d|2[0-3]):([0-5]\\d)-([01]\\d|2[0-3]):([0-5]\\d)");
        private static final java.util.List<String> DAYS = java.util.List.of("Mon", "Tue", "Wed", "Thu", "Fri",
                "Sat", "Sun");

        /** {@code "Sun 03:00-05:00"} (dan na engleskom, 24-satno vrijeme, UTC). */
        public static Window parse(String s) {
            Matcher m = s == null ? null : FORMAT.matcher(s.strip());
            if (m == null || !m.matches()) {
                throw new IllegalArgumentException("Prozor ažuriranja mora biti oblika \"Sun 03:00-05:00\" (dan Mon–Sun, "
                        + "vrijeme UTC): " + s);
            }
            DayOfWeek day = DayOfWeek.of(DAYS.indexOf(m.group(1)) + 1);
            LocalTime start = LocalTime.of(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            LocalTime end = LocalTime.of(Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
            return new Window(day, start, end);
        }

        Duration length() {
            Duration d = Duration.between(start, end);
            return d.isNegative() || d.isZero() ? d.plusDays(1) : d;
        }

        /** Prvo pojavljivanje prozora koje u trenutku {@code now} još nije završilo (može već trajati). */
        public Occurrence next(Instant now) {
            ZonedDateTime t = now.atZone(ZoneOffset.UTC);
            ZonedDateTime s = t.with(TemporalAdjusters.previousOrSame(day)).with(start).withSecond(0).withNano(0);
            while (!s.plus(length()).toInstant().isAfter(now)) {
                s = s.plusWeeks(1);
            }
            return new Occurrence(s.toInstant(), s.plus(length()).toInstant());
        }

        @Override
        public String toString() {
            return DAYS.get(day.getValue() - 1) + " " + start + "-" + end;
        }
    }

    /** Jedno pojavljivanje prozora: [start, end). */
    public record Occurrence(Instant start, Instant end) {

        public boolean contains(Instant t) {
            return !t.isBefore(start) && t.isBefore(end);
        }
    }
}
