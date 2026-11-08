package net.slavus.spaas.compose;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/** Provjerava pravila iz spec 7. */
public final class ComposeValidator {

    private static final String DATA_PREFIX = "./_data/";

    private ComposeValidator() {}

    public static List<Violation> validate(ComposeFile f, ServiceSpec spec, ClusterConfig c, NodeConfig node) {
        List<Violation> out = new ArrayList<>();
        String exposed = spec.expose() == null ? null : spec.expose().container();
        boolean isEdge = node.name().equals(c.edgeNode());

        for (String name : f.containers()) {
            boolean isExposed = name.equals(exposed);

            for (String v : f.volumes(name)) {
                if (!v.startsWith(DATA_PREFIX) || !v.contains(":")) {
                    out.add(new Violation("VOLUME_NOT_UNDER_DATA", name,
                            "Volumen mora biti bind mount pod ./_data/: " + v));
                }
            }

            for (String p : f.ports(name)) {
                if (!(isExposed && isAllowedWgPort(p, spec, c, node, isEdge))) {
                    out.add(new Violation("PUBLIC_PORT", name, "Objavljeni port nije dopušten: " + p));
                }
            }

            List<String> nets = f.networks(name);
            if (!nets.contains("internal")) {
                out.add(new Violation("MISSING_INTERNAL_NETWORK", name, "Kontejner nije na mreži internal"));
            }
            if (!isExposed && nets.contains("edge")) {
                out.add(new Violation("EDGE_ON_NON_EXPOSED", name,
                        "Samo izloženi kontejner smije biti na mreži edge"));
            }
            if (isExposed && spec.domain() != null && !nets.contains("edge")) {
                out.add(new Violation("EXPOSED_NOT_ON_EDGE", name, "Izloženi kontejner nije na mreži edge"));
            }

            if (!f.envFiles(name).contains(".env")) {
                out.add(new Violation("MISSING_ENV_FILE", name, "Nedostaje env_file: .env"));
            }
            if (!f.hasLimits(name)) {
                out.add(new Violation("MISSING_LIMITS", name,
                        "Nedostaju deploy.resources.limits (cpus i memory)"));
            }

            Map<String, String> labels = f.labels(name);
            String backup = labels.get("spaas.backup");
            if (backup == null || !BackupKind.isValidLabel(backup)) {
                out.add(new Violation("MISSING_BACKUP_LABEL", name,
                        "Nedostaje ispravna labela spaas.backup"));
            } else if (backup.equals(BackupKind.SQLITE.label())
                    && (labels.get("spaas.backup.sqlite") == null
                            || labels.get("spaas.backup.sqlite").isBlank())) {
                out.add(new Violation("MISSING_SQLITE_PATH", name,
                        "Za sqlite nedostaje labela spaas.backup.sqlite"));
            }

            if (!"unless-stopped".equals(f.restart(name))) {
                out.add(new Violation("RESTART_POLICY", name, "restart mora biti unless-stopped"));
            }
        }

        if (spec.domain() != null && !spec.domain().endsWith("." + c.baseDomain())) {
            out.add(new Violation("DOMAIN_OUTSIDE_BASE", null,
                    "Domena mora završavati na ." + c.baseDomain() + ": " + spec.domain()));
        }
        return out;
    }

    private static boolean isAllowedWgPort(String entry, ServiceSpec spec, ClusterConfig c, NodeConfig node,
            boolean isEdge) {
        return c.network() == ClusterConfig.Network.WIREGUARD
                && !isEdge
                && node.wgIp() != null
                && spec.hostPort() != null
                && entry.equals(node.wgIp() + ":" + spec.hostPort() + ":" + spec.expose().port());
    }
}
