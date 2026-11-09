package net.slavus.spaas.adopt;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Prije svake radnje koja ponovno učitava firewalld ({@code --set-log-denied}, {@code --reload}, korak vatrozida
 * skripte): runtime stanje mora biti jednako permanent stanju (zone, direct pravila i passthrough, policyji). Reload
 * briše pravila koja postoje samo u runtimeu (npr. ručno dodana bez {@code --permanent}), a to bi odsjeklo postojeće
 * servise. Retci {@code interfaces:} se ne uspoređuju: veze sučelja i zona drži NetworkManager (i Docker za zonu
 * docker) i firewalld ih zadržava kroz reload.
 */
final class FirewalldConsistency {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int MAX_SHOWN = 10;

    private FirewalldConsistency() {}

    /** Ispis stanja firewalld-a: runtime ({@code permanent=false}) ili permanent. */
    static String dump(boolean permanent) {
        return "P=" + (permanent ? "'--permanent'" : "''") + "; set -e; "
                + "for z in $(firewall-cmd $P --get-zones); do echo \"zone $z\"; firewall-cmd $P --zone=\"$z\" "
                + "--list-all; done; echo '== direct'; firewall-cmd $P --direct --get-all-chains; "
                + "firewall-cmd $P --direct --get-all-rules; firewall-cmd $P --direct --get-all-passthroughs; "
                + "for p in $(firewall-cmd $P --get-policies 2>/dev/null || true); do echo \"policy $p\"; "
                + "firewall-cmd $P --policy=\"$p\" --list-all; done";
    }

    /** Retci koji su samo u runtimeu ({@code + runtime}) ili samo u permanent stanju ({@code - permanent}). */
    static List<String> differences(NodeExecutor ex) {
        Set<String> runtime = normalized(ex, false);
        Set<String> permanent = normalized(ex, true);
        List<String> out = new ArrayList<>();
        for (String l : runtime) {
            if (!permanent.contains(l)) out.add("+ runtime: " + l);
        }
        for (String l : permanent) {
            if (!runtime.contains(l)) out.add("- permanent: " + l);
        }
        return out;
    }

    /** Baca ako se runtime i permanent razlikuju; {@code what}: radnja koja bi napravila reload (za poruku). */
    static void require(NodeExecutor ex, String what) {
        List<String> diff = differences(ex);
        if (!diff.isEmpty()) throw new IllegalStateException(message(diff, what));
    }

    static String message(List<String> diff, String what) {
        List<String> shown = diff.subList(0, Math.min(MAX_SHOWN, diff.size()));
        return "firewalld: runtime stanje se razlikuje od permanent (" + String.join("; ", shown)
                + (diff.size() > MAX_SHOWN ? "; još " + (diff.size() - MAX_SHOWN) : "") + "). " + what
                + " ponovno učitava firewalld, a to bi obrisalo pravila koja postoje samo u runtimeu i moglo odsjeći "
                + "postojeće servise. Ništa nije promijenjeno. Ako ta pravila trebaju ostati, spremi ih u permanent "
                + "(u reviziji vatrozida zasebno potvrđenom radnjom confirmRuntimeToPermanent: true, ili ručno "
                + "firewall-cmd --runtime-to-permanent), inače ih makni, pa ponovi.";
    }

    private static Set<String> normalized(NodeExecutor ex, boolean permanent) {
        ExecResult r = ex.exec(dump(permanent), TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Stanje firewalld-a (" + (permanent ? "permanent" : "runtime")
                    + ") nije pročitano: " + r.stderr().strip() + "; ništa nije promijenjeno");
        }
        // svaki redak s odjeljkom (zona, policy, direct), da isto pravilo u drugoj zoni ne prođe kao jednako
        Set<String> out = new LinkedHashSet<>();
        String section = "";
        for (String line : r.stdout().split("\n")) {
            String l = line.strip();
            if (l.startsWith("zone ") || l.startsWith("policy ") || l.equals("== direct")) {
                section = l;
                continue;
            }
            // prazno, veze sučelja i zaglavlje --list-all ("public (default, active)", samo u runtimeu s oznakama)
            if (l.isEmpty() || l.startsWith("interfaces:") || !(line.startsWith(" ") || line.startsWith("\t"))
                    && !section.equals("== direct")) {
                continue;
            }
            out.add(section + " | " + l);
        }
        return out;
    }
}
