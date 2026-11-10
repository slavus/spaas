package net.slavus.spaas.caddy;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.provision.ProfileService;
import net.slavus.spaas.provision.ProvisionService;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Vatrozid edgea za L4 portove: u istom commitu kao Caddyfile mijenja se {@code firewallAllow} u
 * {@code nodes/<edge>.yml} (L4 ključevi koji su otpali se miču, novi dodaju, ostali zapisi ostaju) i iscrtava
 * {@code bootstrap/<edge>.sh}; nakon uspješne primjene Caddyja skripta ide na edge i izvodi se korak
 * {@code --step firewall} (atomska zamjena tablice {@code inet spaas}, kao ponovna primjena profila).
 *
 * <p>Samo uz {@code firewallPolicy: deny}. Uz {@code allow} vatrozid ionako propušta objavljene portove, a uz
 * {@code deferred} (preuzeti edge prije revizije vatrozida) se ne dira: GUI to napominje.
 */
public final class EdgeFirewall {

    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(5);

    private EdgeFirewall() {}

    /**
     * Plan za commit. {@code script} je nova skripta edgea (null: ne izvodi se ništa), {@code note} napomena za GUI
     * (odgođen vatrozid, skripta koja se ne može iscrtati) ili null.
     */
    public record Plan(byte[] script, String note, Set<String> added, Set<String> removed) {

        public static final Plan NONE = new Plan(null, null, Set.of(), Set.of());
    }

    /** L4 ključevi vatrozida ({@code 636/tcp}) iz generiranog dijela Caddyfilea. */
    public static Set<String> keys(byte[] caddyfile) {
        Set<String> out = new LinkedHashSet<>();
        if (caddyfile == null) return out;
        for (String p : CaddyfileRenderer.l4Publishes(caddyfile)) out.add(p.substring(p.indexOf(':') + 1));
        return out;
    }

    /**
     * Upisuje u {@code writes} novi {@code nodes/<edge>.yml} i {@code bootstrap/<edge>.sh} kad se skup L4 portova
     * mijenja ({@code oldCaddyfile} → {@code newCaddyfile}). Zovi unutar RepoLocka.
     *
     * @param authorizedKeys ključevi klastera za skriptu ({@code ClusterKeys.authorizedKeys})
     */
    public static Plan plan(GitStore git, ClusterState state, byte[] oldCaddyfile, byte[] newCaddyfile,
            java.util.function.Supplier<List<String>> authorizedKeys, Map<String, byte[]> writes) {
        Set<String> before = keys(oldCaddyfile);
        Set<String> after = keys(newCaddyfile);
        Set<String> added = new LinkedHashSet<>(after);
        added.removeAll(before);
        Set<String> removed = new LinkedHashSet<>(before);
        removed.removeAll(after);
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null) return Plan.NONE;
        List<String> allow = L4Ports.firewallAllow(edge.firewallAllow(), before, after);
        if (Objects.equals(allow, edge.firewallAllow() == null || edge.firewallAllow().isEmpty() ? null
                : edge.firewallAllow())) {
            return new Plan(null, null, added, removed);
        }
        String policy = edge.effectiveFirewallPolicy();
        if (NodeConfig.FIREWALL_ALLOW.equals(policy)) return new Plan(null, null, added, removed);
        if (!NodeConfig.FIREWALL_DENY.equals(policy)) {
            return new Plan(null, "Vatrozid edge noda " + edge.name() + " je odgođen (firewallPolicy: " + policy
                    + "): L4 portovi " + String.join(", ", after.isEmpty() ? removed : after) + " nisu upisani u "
                    + "firewallAllow; vatrozid servera (ako ga ima) ih mora propustiti", added, removed);
        }
        String path = RepoPaths.nodeYml(edge.name());
        byte[] current = writes.containsKey(path) ? writes.get(path) : git.read(path).orElse(null);
        if (current == null) return Plan.NONE;
        ObjectNode yml = RepoYaml.read(current, ObjectNode.class);
        if (allow == null) {
            yml.remove("firewallAllow");
        } else {
            ArrayNode arr = yml.putArray("firewallAllow");
            allow.forEach(arr::add);
        }
        writes.put(path, RepoYaml.write(yml));
        Map<String, String> failed = new java.util.TreeMap<>();
        ProfileService.renderInto(git, state.withNode(withAllow(edge, allow)), List.of(edge.name()),
                authorizedKeys.get(), failed, writes);
        String script = RepoPaths.bootstrapScript(edge.name());
        if (failed.containsKey(edge.name())) {
            return new Plan(null, "Skripta edge noda se ne može iscrtati (" + failed.get(edge.name())
                    + "): firewallAllow je upisan, a vatrozid se primjenjuje ponovnom primjenom profila", added,
                    removed);
        }
        if (!writes.containsKey(script)) {
            return new Plan(null, git.read(script).isEmpty() ? "Edge node nema " + script + " u repou: "
                    + "firewallAllow je upisan, ali vatrozid na nodeu nije promijenjen" : null, added, removed);
        }
        return new Plan(writes.get(script), null, added, removed);
    }

    private static NodeConfig withAllow(NodeConfig n, List<String> allow) {
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(),
                n.wgIp(), n.labels(), n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), n.os(),
                n.origin(), allow, n.hw(), n.dockerVersion(), n.provisioning(), n.provisioningStep(),
                n.firewallPolicy(), n.updates(), n.backupSshKey(), n.schedulable(), n.scriptStale());
    }

    /**
     * Skripta na edge ({@value ProvisionService#SCRIPT}) i korak vatrozida. Null kad je uspjelo, inače poruka; zovi
     * dok se drži {@code NodeOps} edgea.
     */
    public static String apply(NodeExecutor edge, Plan plan) {
        if (plan.script() == null) return null;
        try {
            ExecResult mk = edge.exec("mkdir -p /etc/spaas && chmod 700 /etc/spaas", Duration.ofSeconds(30));
            if (!mk.ok()) return "Vatrozid edgea nije primijenjen: /etc/spaas nije stvoren: " + mk.stderr().strip();
            edge.write(ProvisionService.SCRIPT, plan.script(), "700");
            ExecResult r = edge.exec("bash " + ProvisionService.SCRIPT + " --step firewall", STEP_TIMEOUT);
            if (!r.ok()) {
                String err = r.stderr().strip().isEmpty() ? r.stdout().strip() : r.stderr().strip();
                return "Vatrozid edgea nije primijenjen (izlaz " + r.exitCode() + "): " + tail(err)
                        + "; ponovi ponovnom primjenom profila edge noda";
            }
            return null;
        } catch (RuntimeException e) {
            return "Vatrozid edgea nije primijenjen: " + e.getMessage();
        }
    }

    private static String tail(String s) {
        return s.length() <= 400 ? s : "…" + s.substring(s.length() - 400);
    }
}
