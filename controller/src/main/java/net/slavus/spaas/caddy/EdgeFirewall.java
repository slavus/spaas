package net.slavus.spaas.caddy;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.provision.ClusterKeys;
import net.slavus.spaas.provision.ProfileService;
import net.slavus.spaas.provision.ProvisionService;
import net.slavus.spaas.provision.StaleScript;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Vatrozid edgea za L4 portove. L4 portove drži kontroler u vlastitom popisu {@code l4Allow} u
 * {@code nodes/<edge>.yml} (odvojeno od {@code firewallAllow}: revizija i ručni portovi), uvijek jednako skupu L4
 * slušatelja iz Caddyfilea. U istom commitu kao Caddyfile mijenja se {@code l4Allow} i iscrtava
 * {@code bootstrap/<edge>.sh}; vatrozid edgea tada čeka primjenu ({@code ApplyState#edgeFirewallPending}). Nakon
 * uspješne primjene Caddyja ({@link #applyPending}) na edge ide skripta iz gita kakva je u tom trenutku (ne snimka
 * iz plana, pa kasniji commit ne može vratiti stariju) i izvodi se korak {@code --step firewall}.
 *
 * <p>Samo uz {@code firewallPolicy: deny}. Uz {@code allow} vatrozid ionako propušta objavljene portove, a uz
 * {@code deferred} (preuzeti edge prije revizije vatrozida) se ne dira: GUI to napominje.
 */
public final class EdgeFirewall {

    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(5);

    private EdgeFirewall() {}

    /**
     * Plan za commit. {@code changed}: {@code l4Allow} i skripta edgea su u {@code writes}, vatrozid čeka primjenu;
     * {@code note} napomena za GUI (odgođen vatrozid, skripta koja se ne može iscrtati) ili null; {@code added} i
     * {@code removed} su L4 ključevi u odnosu na prethodni Caddyfile (rekreacija Caddyja).
     */
    public record Plan(boolean changed, String note, Set<String> added, Set<String> removed) {

        public static final Plan NONE = new Plan(false, null, Set.of(), Set.of());
    }

    /** L4 ključevi vatrozida ({@code 636/tcp}) iz generiranog dijela Caddyfilea. */
    public static Set<String> keys(byte[] caddyfile) {
        Set<String> out = new LinkedHashSet<>();
        if (caddyfile == null) return out;
        for (String p : CaddyfileRenderer.l4Publishes(caddyfile)) out.add(p.substring(p.indexOf(':') + 1));
        return out;
    }

    /**
     * Upisuje u {@code writes} novi {@code nodes/<edge>.yml} ({@code l4Allow} = L4 ključevi {@code newCaddyfile}) i
     * {@code bootstrap/<edge>.sh} kad se razlikuje od zapisanog. Zovi unutar RepoLocka.
     *
     * @param authorizedKeys ključevi klastera za skriptu ({@code ClusterKeys.authorizedKeys}), samo kad treba
     */
    public static Plan plan(GitStore git, ClusterState state, byte[] oldCaddyfile, byte[] newCaddyfile,
            Supplier<List<String>> authorizedKeys, Map<String, byte[]> writes) {
        Set<String> before = keys(oldCaddyfile);
        Set<String> after = keys(newCaddyfile);
        Set<String> added = new LinkedHashSet<>(after);
        added.removeAll(before);
        Set<String> removed = new LinkedHashSet<>(before);
        removed.removeAll(after);
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null) return new Plan(false, null, added, removed);
        List<String> wanted = after.isEmpty() ? null : sorted(after);
        List<String> current = edge.l4Allow() == null || edge.l4Allow().isEmpty() ? null : edge.l4Allow();
        if (Objects.equals(wanted, current)) return new Plan(false, null, added, removed);
        String policy = edge.effectiveFirewallPolicy();
        if (NodeConfig.FIREWALL_ALLOW.equals(policy)) return new Plan(false, null, added, removed);
        if (!NodeConfig.FIREWALL_DENY.equals(policy)) {
            if (added.isEmpty() && removed.isEmpty()) return new Plan(false, null, added, removed);
            return new Plan(false, "Vatrozid gatewaya " + edge.name() + " je odgođen (firewallPolicy: " + policy
                    + "): L4 portovi " + String.join(", ", after.isEmpty() ? removed : after) + " nisu upisani u "
                    + "vatrozid; vatrozid servera (ako ga ima) ih mora propustiti", added, removed);
        }
        String path = RepoPaths.nodeYml(edge.name());
        byte[] yamlNow = writes.containsKey(path) ? writes.get(path) : git.read(path).orElse(null);
        if (yamlNow == null) return new Plan(false, null, added, removed);
        ObjectNode yml = RepoYaml.read(yamlNow, ObjectNode.class);
        if (wanted == null) {
            yml.remove("l4Allow");
        } else {
            ArrayNode arr = yml.putArray("l4Allow");
            wanted.forEach(arr::add);
        }
        writes.put(path, RepoYaml.write(yml));
        Map<String, String> failed = new java.util.TreeMap<>();
        ProfileService.renderInto(git, state.withNode(withL4Allow(edge, wanted)), List.of(edge.name()),
                authorizedKeys.get(), failed, writes);
        String script = RepoPaths.bootstrapScript(edge.name());
        if (failed.containsKey(edge.name())) {
            return new Plan(false, "Skripta gatewaya se ne može iscrtati (" + failed.get(edge.name())
                    + "): l4Allow je upisan, a vatrozid se primjenjuje ponovnom primjenom profila", added, removed);
        }
        if (!writes.containsKey(script) && git.read(script).isEmpty()) {
            return new Plan(false, "Gateway nema " + script + " u repou: l4Allow je upisan, ali vatrozid na nodeu "
                    + "nije promijenjen", added, removed);
        }
        return new Plan(true, null, added, removed);
    }

    private static List<String> sorted(Set<String> keys) {
        List<String> out = new ArrayList<>(keys);
        out.sort(java.util.Comparator.<String>comparingInt(k -> Integer.parseInt(k.substring(0, k.indexOf('/'))))
                .thenComparing(k -> k));
        return out;
    }

    private static NodeConfig withL4Allow(NodeConfig n, List<String> l4Allow) {
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(),
                n.wgIp(), n.labels(), n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), n.os(),
                n.origin(), n.firewallAllow(), n.hw(), n.dockerVersion(), n.provisioning(), n.provisioningStep(),
                n.firewallPolicy(), n.updates(), n.backupSshKey(), n.schedulable(), n.scriptStale(), l4Allow,
                n.driftAccepted(), n.publicAddress());
    }

    /**
     * Razlike L4 portova edgea za watcher (deny): ključevi slušatelja koji nisu ni u {@code l4Allow} ni u
     * {@code firewallAllow} ({@code missing}) i ključevi u {@code l4Allow} bez slušatelja ({@code extra}).
     */
    public record Drift(List<String> missing, List<String> extra) {}

    public static Drift drift(NodeConfig edge, byte[] caddyfile) {
        Set<String> keys = keys(caddyfile);
        List<String> l4 = edge.l4Allow() == null ? List.of() : edge.l4Allow();
        List<String> fw = edge.firewallAllow() == null ? List.of() : edge.firewallAllow();
        List<String> missing = keys.stream().filter(k -> !l4.contains(k) && !fw.contains(k)).toList();
        List<String> extra = l4.stream().filter(k -> !keys.contains(k)).toList();
        return new Drift(missing, extra);
    }

    /**
     * Vatrozid koji čeka nakon primjene Caddyja, izvan RepoLocka: drži {@code NodeOps} edgea (čeka bravu) i primjenjuje
     * {@link #applyPending}; uspjeh briše oznaku čekanja. Null kad je primijenjen, inače poruka. Pozivatelj provjerava
     * da vatrozid čeka ({@code ApplyState#edgeFirewallPending} odmah nakon vlastite primjene Caddyja).
     */
    public static String applyPendingHeld(GitStore git, net.slavus.spaas.change.NodeExecutors executors,
            net.slavus.spaas.node.NodeOps nodeOps, net.slavus.spaas.change.ApplyState applyState, String edgeName) {
        try {
            return nodeOps.hold(edgeName, "vatrozid gatewaya (L4 portovi)", () -> {
                try (NodeExecutor ex = executors.forNode(edgeName)) {
                    String e = applyPending(git, ex, edgeName);
                    if (e == null) applyState.setEdgeFirewallPending(false);
                    return e;
                }
            });
        } catch (RuntimeException e) {
            return "Vatrozid gatewaya nije primijenjen (čeka): " + e.getMessage();
        }
    }

    /**
     * Skripta edgea iz gita (u trenutku primjene) na edge ({@value ProvisionService#SCRIPT}) i korak vatrozida.
     * Null kad je uspjelo ili nema skripte; inače poruka. Zovi dok se drži {@code NodeOps} edgea.
     */
    public static String applyPending(GitStore git, NodeExecutor edge, String edgeName) {
        byte[] script;
        try {
            script = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                NodeConfig n = s.nodes().get(edgeName);
                byte[] b = git.read(RepoPaths.bootstrapScript(edgeName)).orElse(null);
                if (n == null || b == null) return null;
                StaleScript.require(edgeName, n, b, ClusterKeys.revoked(git));
                return b;
            });
        } catch (RuntimeException e) {
            return "Vatrozid gatewaya nije primijenjen: " + e.getMessage();
        }
        if (script == null) return null;
        try {
            ExecResult mk = edge.exec("mkdir -p /etc/spaas && chmod 700 /etc/spaas", Duration.ofSeconds(30));
            if (!mk.ok()) return "Vatrozid gatewaya nije primijenjen: /etc/spaas nije stvoren: " + mk.stderr().strip();
            edge.write(ProvisionService.SCRIPT, script, "700");
            ExecResult r = edge.exec("bash " + ProvisionService.SCRIPT + " --step firewall", STEP_TIMEOUT);
            if (!r.ok()) {
                String err = r.stderr().strip().isEmpty() ? r.stdout().strip() : r.stderr().strip();
                return "Vatrozid gatewaya nije primijenjen (izlaz " + r.exitCode() + "): " + tail(err)
                        + "; ponovi ponovnom primjenom profila gatewaya";
            }
            return null;
        } catch (RuntimeException e) {
            return "Vatrozid gatewaya nije primijenjen: " + e.getMessage();
        }
    }

    private static String tail(String s) {
        return s.length() <= 400 ? s : "…" + s.substring(s.length() - 400);
    }
}
