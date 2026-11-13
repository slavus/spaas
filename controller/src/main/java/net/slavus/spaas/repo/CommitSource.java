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
        return tag(message, java.util.Map.of());
    }

    private static final java.util.regex.Pattern EXTRA_KEY = java.util.regex.Pattern.compile("^Spaas-[A-Z][A-Za-z]*(?:-[A-Z][A-Za-z]*)*$");

    /**
     * Poruka s dodatnim trailerima ({@code Spaas-Backup}, {@code Spaas-Upgrade}...) prije {@value #TRAILER}, redom iz
     * mape. Ključ mora biti {@code Spaas-<Riječ>[-<Riječ>…]} (npr. {@code Spaas-Repo-Format}; ne {@value #TRAILER}), a vrijednost jedan redak.
     */
    public String tag(String message, java.util.Map<String, String> extra) {
        StringBuilder sb = new StringBuilder(message.strip()).append("\n\n");
        for (var e : extra.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || !EXTRA_KEY.matcher(k).matches() || k.equals(TRAILER)) {
                throw new IllegalArgumentException("Neispravan trailer commita: " + k);
            }
            if (v == null || v.isBlank() || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Neispravna vrijednost traileru " + k);
            }
            sb.append(k).append(": ").append(v.strip()).append('\n');
        }
        if (this == PUSH) {
            return extra.isEmpty() ? message : sb.toString().stripTrailing();
        }
        return sb.append(TRAILER).append(": ").append(value()).toString();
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
