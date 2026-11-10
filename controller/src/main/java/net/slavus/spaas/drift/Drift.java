package net.slavus.spaas.drift;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Razlika između gita i stvarnog stanja: servisa na nodeu ({@code service}), Caddyfilea na edgeu ({@code caddy}) ili
 * noda prema profilu ({@code node}). {@code subject} je servis, edge ili node; {@code files} su odjeljci diffa
 * ({@code === ime ===}), a {@code acceptBlocked} razlog zašto se drift ne može prihvatiti u git (null kad može).
 * {@code diff} nikad ne sadrži vrijednosti iz .env.
 */
public record Drift(String kind, String subject, String node, Instant detectedAt, String diff, List<String> files,
        String acceptBlocked) {

    public static final String SERVICE = "service";
    public static final String CADDY = "caddy";
    public static final String NODE = "node";
    public static final Set<String> KINDS = Set.of(SERVICE, CADDY, NODE);

    private static final String SECTION = "=== ";
    private static final String SECTION_END = " ===";

    public Drift {
        files = files == null ? sections(diff) : List.copyOf(files);
    }

    /** Drift servisa; datoteke su odjeljci diffa. */
    public Drift(String service, String node, Instant detectedAt, String diff) {
        this(SERVICE, service, node, detectedAt, diff, null, null);
    }

    /** Servis kad je ovo drift servisa, inače null. */
    public String service() {
        return SERVICE.equals(kind) ? subject : null;
    }

    /** Ista razlika s drugim vremenom otkrivanja. */
    Drift since(Instant at) {
        return new Drift(kind, subject, node, at, diff, files, acceptBlocked);
    }

    /** Bez odjeljaka {@code accepted}; null kad ne ostaje nijedan. */
    Drift without(Set<String> accepted) {
        StringBuilder out = new StringBuilder();
        boolean keep = true;
        for (String line : diff.split("\n", -1)) {
            String name = sectionName(line);
            if (name != null) {
                keep = !accepted.contains(name);
            }
            if (keep) {
                out.append(line).append('\n');
            }
        }
        String left = out.toString().replaceAll("\n+$", "\n");
        List<String> remaining = files.stream().filter(f -> !accepted.contains(f)).toList();
        return remaining.isEmpty() ? null
                : new Drift(kind, subject, node, detectedAt, left.isBlank() ? "" : left, remaining, acceptBlocked);
    }

    /** Imena odjeljaka {@code === ime ===} redom kojim su u diffu. */
    static List<String> sections(String diff) {
        List<String> out = new ArrayList<>();
        if (diff != null) {
            diff.lines().map(Drift::sectionName).filter(n -> n != null && !out.contains(n)).forEach(out::add);
        }
        return List.copyOf(out);
    }

    private static String sectionName(String line) {
        return line.startsWith(SECTION) && line.endsWith(SECTION_END) && line.length() > 8
                ? line.substring(SECTION.length(), line.length() - SECTION_END.length()) : null;
    }
}
