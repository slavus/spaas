package net.slavus.spaas.repo;

import java.time.Instant;
import java.util.List;

/**
 * Commit za povijest. {@code message} je bez traileru; {@code source} je gui, drift, job ili push;
 * {@code service} je servis čije su datoteke promijenjene (null ako nijedan ili više njih).
 * {@code backupTs}: snimka napravljena prije ove promjene ({@code Spaas-Backup}), {@code upgrade}: nadogradnja
 * kontejnera ({@code Spaas-Upgrade}), {@code rollbackTs}: oznaka posla povratka na stanje prije
 * ({@code Spaas-Rollback}, {@code yyyyMMdd-HHmmss}); null kad traileri ne postoje ili su neispravni; ostali su null kad traileri ne postoje ili su neispravni ({@link CommitTrailers}).
 */
public record CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths,
        CommitSource source, String service, String backupTs, UpgradeInfo upgrade, String rollbackTs,
        String upgradeTs) {

    /** Bez oznake posla nove glavne verzije Postgresa ({@code Spaas-UpgradeTs}). */
    public CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths,
            CommitSource source, String service, String backupTs, UpgradeInfo upgrade, String rollbackTs) {
        this(id, shortId, message, author, time, paths, source, service, backupTs, upgrade, rollbackTs, null);
    }

    public CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths,
            CommitSource source, String service, String backupTs, UpgradeInfo upgrade) {
        this(id, shortId, message, author, time, paths, source, service, backupTs, upgrade, null);
    }

    /** Nadogradnja kontejnera iz traileru {@code Spaas-Upgrade: <kontejner> <stari> <novi>[ pg-major]}. */
    public record UpgradeInfo(String container, String from, String to, boolean pgMajor) {}

    public CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths,
            CommitSource source, String service) {
        this(id, shortId, message, author, time, paths, source, service, null, null);
    }

    /** Servis iz putanja services/&lt;ime&gt;/...; null ako putanje dotiču nula ili više servisa. */
    public static String serviceOf(List<String> paths) {
        String found = null;
        for (String p : paths) {
            if (!p.startsWith("services/")) continue;
            int slash = p.indexOf('/', "services/".length());
            if (slash < 0) continue;
            String name = p.substring("services/".length(), slash);
            if (found == null) found = name;
            else if (!found.equals(name)) return null;
        }
        return found;
    }
}
