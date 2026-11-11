package net.slavus.spaas.repo;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Traileri spaas commita: zadnji odlomak poruke, u kojem je svaki redak {@code Ključ: vrijednost}, a barem jedan
 * ključ počinje sa {@value #PREFIX} (npr. {@code Spaas-Backup}, {@code Spaas-Upgrade}, {@code Spaas-Source}). Odlomak
 * bez spaas ključa (npr. samo {@code Co-Authored-By}) nije blok traileru, pa poruka ostaje kakva jest.
 *
 * <p>Vrijednosti dolaze iz gita, koji može pisati bilo tko s pravom pusha: {@link #backupTs} i {@link #upgrade}
 * prihvaćaju samo strogi oblik, inače vraćaju null.
 */
public final class CommitTrailers {

    public static final String PREFIX = "Spaas-";
    public static final String BACKUP = "Spaas-Backup";
    public static final String UPGRADE = "Spaas-Upgrade";
    /** Oznaka posla povratka na stanje prije ({@code yyyyMMdd-HHmmss}, kao u imenima direktorija u {@code _old/}). */
    public static final String ROLLBACK = "Spaas-Rollback";
    private static final Pattern ROLLBACK_TS = Pattern.compile("^\\d{8}-\\d{6}$");
    public static final String PG_MAJOR = "pg-major";
    /**
     * Oznaka posla nove glavne verzije Postgresa ({@code yyyyMMdd-HHmmss}, kao u {@code _old/<dir>.<stara>-<ts>}): po
     * njoj se nakon pada kontrolera prepoznaje da je posao commitan.
     */
    public static final String UPGRADE_TS = "Spaas-UpgradeTs";

    private static final Pattern LINE = Pattern.compile("^([A-Za-z][A-Za-z0-9-]*): (.*)$");
    private static final Pattern TS = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$");
    private static final Pattern CONTAINER = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}$");
    private static final Pattern TAG = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$");

    private CommitTrailers() {}

    /** Ključ → vrijednost iz bloka traileru (redoslijed iz poruke); prazno kad bloka nema. */
    public static Map<String, String> parse(String message) {
        Block b = block(message);
        return b == null ? Map.of() : b.trailers();
    }

    /** Poruka bez bloka traileru (ako ga ima), bez praznih redaka na kraju; CRLF postaje LF. */
    public static String strip(String message) {
        if (message == null) return "";
        String m = normalize(message);
        Block b = block(m);
        return b == null ? m.strip() : m.substring(0, b.start()).strip();
    }

    private record Block(int start, Map<String, String> trailers) {}

    private static String normalize(String message) {
        return message.replace("\r\n", "\n").stripTrailing();
    }

    private static Block block(String message) {
        if (message == null) return null;
        String m = normalize(message);
        // zadnji odlomak: iza zadnjeg praznog retka (ili cijela poruka)
        int sep = m.lastIndexOf("\n\n");
        int start = sep < 0 ? 0 : sep + 2;
        String last = m.substring(start);
        if (last.isBlank()) return null;
        Map<String, String> out = new LinkedHashMap<>();
        boolean spaas = false;
        for (String line : last.split("\n", -1)) {
            Matcher x = LINE.matcher(line.strip());
            if (!x.matches()) return null;
            out.putIfAbsent(x.group(1), x.group(2).strip());
            if (x.group(1).startsWith(PREFIX)) spaas = true;
        }
        return spaas ? new Block(start, java.util.Collections.unmodifiableMap(out)) : null;
    }

    /** Trenutak snimke iz {@code Spaas-Backup} ili null kad ga nema ili nije strogi ISO trenutak (UTC). */
    public static String backupTs(Map<String, String> trailers) {
        String v = trailers.get(BACKUP);
        if (v == null || !TS.matcher(v).matches()) return null;
        try {
            Instant.parse(v);
            return v;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Oznaka posla iz {@code Spaas-UpgradeTs} ili null kad je nema ili nije {@code yyyyMMdd-HHmmss}. */
    public static String upgradeTs(Map<String, String> trailers) {
        String v = trailers.get(UPGRADE_TS);
        return v != null && ROLLBACK_TS.matcher(v).matches() ? v : null;
    }

    /** Oznaka povratka iz {@code Spaas-Rollback} ili null kad je nema ili nije {@code yyyyMMdd-HHmmss}. */
    public static String rollbackTs(Map<String, String> trailers) {
        String v = trailers.get(ROLLBACK);
        return v != null && ROLLBACK_TS.matcher(v).matches() ? v : null;
    }

    /** Nadogradnja iz {@code Spaas-Upgrade: <kontejner> <stari> <novi>[ pg-major]} ili null kad nije u tom obliku. */
    public static CommitInfo.UpgradeInfo upgrade(Map<String, String> trailers) {
        String v = trailers.get(UPGRADE);
        if (v == null) return null;
        String[] p = v.split(" ", -1);
        if (p.length != 3 && p.length != 4) return null;
        if (p.length == 4 && !p[3].equals(PG_MAJOR)) return null;
        if (!CONTAINER.matcher(p[0]).matches() || !TAG.matcher(p[1]).matches() || !TAG.matcher(p[2]).matches()) {
            return null;
        }
        return new CommitInfo.UpgradeInfo(p[0], p[1], p[2], p.length == 4);
    }

    /** Vrijednost traileru {@code Spaas-Upgrade}. */
    public static String upgradeValue(String container, String from, String to, boolean pgMajor) {
        String v = container + " " + from + " " + to + (pgMajor ? " " + PG_MAJOR : "");
        if (upgrade(Map.of(UPGRADE, v)) == null) {
            throw new IllegalArgumentException("Neispravan trailer nadogradnje: " + v);
        }
        return v;
    }
}
