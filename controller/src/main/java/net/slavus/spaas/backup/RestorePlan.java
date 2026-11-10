package net.slavus.spaas.backup;

import java.util.List;

/**
 * Plan vraćanja snimke {@code ts} (oblik direktorija {@code yyyyMMdd'T'HHmmss'Z'}) servisa {@code service}.
 *
 * <ul>
 *   <li>{@code scope}: {@code all}, {@code db} ili {@code files};</li>
 *   <li>{@code target}: {@code inplace} (preko postojećeg), {@code copy} (novi servis {@code targetService} =
 *       {@code <service>-restore} na nodeu {@code node}, bez domene) ili {@code move} (premještanje: samo podaci u
 *       {@code <base>/<service>} noda {@code node});</li>
 *   <li>{@code node}: node na kojem se vraća (cilj); {@code serviceNode}: node servisa (za inplace isti);</li>
 *   <li>{@code repository}: restic repozitorij iz kojeg se snimka dohvaća jer je nema lokalno (ili je kopija na
 *       drugom nodeu), ili null;</li>
 *   <li>{@code steps} i {@code warnings}: za GUI (prije potvrde).</li>
 * </ul>
 */
public record RestorePlan(
        String service,
        String ts,
        String scope,
        String target,
        String node,
        String serviceNode,
        String targetService,
        String repository,
        List<String> steps,
        List<String> warnings) {

    public static final String ALL = "all";
    public static final String DB = "db";
    public static final String FILES = "files";
    public static final List<String> SCOPES = List.of(ALL, DB, FILES);
    public static final String INPLACE = "inplace";
    public static final String COPY = "copy";
    public static final List<String> TARGETS = List.of(INPLACE, COPY);
    /**
     * Premještanje ({@code RestoreService#planMove}): podaci snimke u {@code <base>/<svc>} ciljnog noda, isto ime
     * servisa, bez commita i bez pokretanja aplikacije; nije među {@link #TARGETS} (ne nudi se kao obično vraćanje).
     */
    public static final String MOVE = "move";

    public RestorePlan {
        steps = List.copyOf(steps);
        warnings = List.copyOf(warnings);
    }

    public boolean inplace() {
        return INPLACE.equals(target);
    }

    public boolean move() {
        return MOVE.equals(target);
    }

    /** Kopija na nodeu koji nije node servisa: snimka uvijek iz restica, s privremenim vjerodajnicama. */
    public boolean crossNode() {
        return !node.equals(serviceNode);
    }

    public boolean includesDb() {
        return !FILES.equals(scope);
    }

    public boolean includesFiles() {
        return !DB.equals(scope);
    }
}
