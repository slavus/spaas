package net.slavus.spaas.repo;

import java.util.Locale;

/**
 * Izvor commita, zapisan u trailer {@value #TRAILER}. Commit bez traileru dolazi izvana ({@link #PUSH}).
 */
public enum CommitSource {
    /** promjena iz GUI-ja kroz ChangeService */
    GUI,
    /** prihvaćena ručna izmjena s noda */
    DRIFT,
    /** pozadinski posao (restore, pretvorba, brisanje, hardening, provizioniranje, katalog, ključevi...) */
    JOB,
    /** netko je pushao u repo */
    PUSH;

    public static final String TRAILER = "Spaas-Source";

    @com.fasterxml.jackson.annotation.JsonValue
    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Poruka s trailerom na kraju; PUSH se ne zapisuje. */
    public String tag(String message) {
        if (this == PUSH) return message;
        return message.strip() + "\n\n" + TRAILER + ": " + value();
    }

    /** Nepoznata ili odsutna vrijednost je {@link #PUSH}. */
    public static CommitSource parse(String value) {
        if (value == null) return PUSH;
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "gui" -> GUI;
            case "drift" -> DRIFT;
            case "job" -> JOB;
            default -> PUSH;
        };
    }
}
