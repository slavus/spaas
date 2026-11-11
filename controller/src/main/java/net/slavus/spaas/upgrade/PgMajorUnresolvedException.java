package net.slavus.spaas.upgrade;

import java.util.List;

/**
 * Nedovršena nova glavna verzija Postgresa ne može se potvrditi kao riješena: na nodeu je stari direktorij još u
 * {@code _old/} (ili je ondje nešto drugo), a u {@code _data/<dir>} nije upisani direktorij (409).
 */
public class PgMajorUnresolvedException extends RuntimeException {

    public static final String CODE = "PG_MAJOR_UNRESOLVED";

    private final List<String> paths;

    public PgMajorUnresolvedException(String svc, List<String> paths) {
        super("Servis " + svc + " se ne pušta: stari podaci su još u " + String.join(", ", paths) + ", a u _data nije"
                + " upisani direktorij. Vrati stari direktorij na mjesto (mv u _data/<dir>) ili, kad si provjerio"
                + " da nova verzija radi s vraćenim podacima, premjesti ga izvan _old/ pa potvrdi ponovno.");
        this.paths = List.copyOf(paths);
    }

    public List<String> paths() {
        return paths;
    }
}
