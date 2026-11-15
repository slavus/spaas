package net.slavus.spaas.compose;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.EnvFile;

/** Prilagođava zalijepljeni compose pravilima iz spec 7. */
public final class ComposeImporter {

    private static final String DATA_PREFIX = "./_data/";

    private ComposeImporter() {}

    /** Objava izloženog kontejnera na wg IP-u ne-edge noda (spec 8): {@code "<wgIp>:<hostPort>:<port>"}. */
    public record WgPublish(String wgIp, int hostPort) {}

    /** Uvoz za edge node (ili Swarm): izloženi kontejner je na mreži {@code edge}. */
    public static ImportResult importCompose(byte[] yaml, String serviceName) {
        return importCompose(yaml, serviceName, null);
    }

    /**
     * {@code wg == null}: izloženi kontejner ide na mrežu {@code edge}. Inače (ne-edge node u WireGuard načinu)
     * nijedan kontejner nije na mreži {@code edge}, a izloženi objavljuje svoj port na wg IP-u noda.
     */
    public static ImportResult importCompose(byte[] yaml, String serviceName, WgPublish wg) {
        return importCompose(yaml, serviceName, wg, net.slavus.spaas.repo.ClusterConfig.LEGACY_GATEWAY_NETWORK);
    }

    /** Kao {@link #importCompose(byte[], String, WgPublish)}, s mrežom gatewaya klastera {@code gw}. */
    public static ImportResult importCompose(byte[] yaml, String serviceName, WgPublish wg, String gw) {
        ServiceName.validate(serviceName);
        ComposeFile f = ComposeFile.parse(yaml);
        List<String> notes = new ArrayList<>();
        List<String> containers = f.containers();

        String exposed = null;
        Integer exposedPort = null;
        for (String c : containers) {
            Integer p = firstTargetPort(f.service(c).get("ports"));
            if (!f.ports(c).isEmpty() && exposed == null && p != null) {
                exposed = c;
                exposedPort = p;
            }
        }

        // _data/<ime> koje compose već koristi ne smije se dodijeliti drugom volumenu
        Set<String> usedDirs = new HashSet<>();
        for (String c : containers) {
            for (String v : f.volumes(c)) {
                if (v.startsWith(DATA_PREFIX) && v.contains(":")) {
                    String source = v.substring(DATA_PREFIX.length(), v.indexOf(':'));
                    int slash = source.indexOf('/');
                    usedDirs.add(slash < 0 ? source : source.substring(0, slash));
                }
            }
        }

        EnvFile env = new EnvFile(List.of());
        for (String c : containers) {
            Map<String, Object> svc = f.service(c);

            if (!f.ports(c).isEmpty()) {
                svc.remove("ports");
                notes.add("Uklonjeni objavljeni portovi kontejnera " + c + ".");
            }

            if (svc.remove("container_name") != null) {
                notes.add("Kontejner " + c + ": uklonjeno: container_name (ime određuje compose).");
            }
            if (svc.get("deploy") instanceof Map<?, ?> deploy && deploy.remove("replicas") != null) {
                notes.add("Kontejner " + c + ": uklonjeno: deploy.replicas.");
            }

            convertVolumes(c, svc, f.volumes(c), usedDirs, notes);

            Map<String, String> envVars = readEnvironment(svc.get("environment"));
            if (svc.remove("environment") != null) {
                for (Map.Entry<String, String> e : envVars.entrySet()) {
                    env = env.with(e.getKey(), e.getValue());
                }
                notes.add("Varijable okoline kontejnera " + c + " premještene su u .env.");
            }

            List<String> nets = new ArrayList<>(List.of("internal"));
            if (c.equals(exposed) && wg == null) {
                nets.add(gw);
            }
            if (!nets.equals(f.networks(c))) {
                List<String> dropped = f.networks(c).stream()
                        .filter(n -> !n.equals("internal") && !n.equals(gw)).toList();
                if (!dropped.isEmpty()) {
                    notes.add("Kontejner " + c + ": uklonjeno: vlastite mreže " + String.join(", ", dropped) + ".");
                }
                svc.put("networks", nets);
                notes.add("Kontejner " + c + " postavljen je na mreže " + String.join(", ", nets) + ".");
            }

            List<String> envFiles = f.envFiles(c);
            if (!envFiles.equals(List.of(".env"))) {
                svc.put("env_file", ".env");
                List<String> extra = envFiles.stream().filter(e -> !e.equals(".env")).toList();
                if (!extra.isEmpty()) {
                    notes.add("Kontejner " + c + ": uklonjeno: dodatni env_file zapisi " + String.join(", ", extra)
                            + ".");
                }
                if (!envFiles.contains(".env")) {
                    notes.add("Dodan env_file .env kontejneru " + c + ".");
                }
            }
            if (!"unless-stopped".equals(f.restart(c))) {
                svc.put("restart", "unless-stopped");
                notes.add("Kontejneru " + c + " postavljen je restart unless-stopped.");
            }
            if (!f.hasLimits(c)) {
                addLimits(svc);
                notes.add("Kontejneru " + c + " dodani su zadani limiti (1 CPU, 512 MB).");
            }

            Map<String, String> labels = f.labels(c);
            if (!labels.containsKey("spaas.backup")) {
                BackupKind kind = BackupKind.detect(f.image(c), !f.volumes(c).isEmpty());
                labels.put("spaas.backup", kind.label());
                svc.put("labels", new LinkedHashMap<String, Object>(labels));
                notes.add("Kontejneru " + c + " dodana je labela spaas.backup: " + kind.label() + ".");
            }
        }

        Map<String, Object> root = f.root();
        if (root.remove("volumes") != null) {
            notes.add("Uklonjeni su imenovani volumeni na vrhu datoteke.");
        }
        Map<String, Object> nets = new LinkedHashMap<>();
        nets.put("internal", new LinkedHashMap<>());
        if (exposed != null && wg == null) {
            nets.put(gw, new LinkedHashMap<>(Map.of("external", true)));
        }
        root.put("networks", nets);

        ComposeFile out = f;
        if (exposed != null && wg != null) {
            out = f.publishOnWg(exposed, wg.wgIp(), wg.hostPort(), exposedPort);
            notes.add("Kontejner " + exposed + " objavljuje " + out.ports(exposed).get(0)
                    + " (samo na wg IP-u noda); Caddy na gatewayu dolazi na tu adresu.");
        }
        return new ImportResult(out.toYaml(), env, exposed, exposedPort, List.copyOf(notes));
    }

    private static void convertVolumes(String c, Map<String, Object> svc, List<String> volumes,
            Set<String> usedDirs, List<String> notes) {
        if (volumes.isEmpty()) {
            return;
        }
        List<String> out = new ArrayList<>();
        boolean changed = false;
        for (String v : volumes) {
            if (v.startsWith(DATA_PREFIX) && v.contains(":")) {
                out.add(v);
                continue;
            }
            String dir = freeDir(c, usedDirs);
            int colon = v.indexOf(':');
            String source = colon < 0 ? v : v.substring(0, colon);
            String rest = colon < 0 ? v : v.substring(colon + 1);
            String converted;
            if (isFileSource(source)) {
                String file = source.substring(source.lastIndexOf('/') + 1);
                converted = DATA_PREFIX + dir + "/" + file + ":" + rest;
                notes.add("Volumen " + v + " kontejnera " + c + " je datoteka i prepisan je u " + converted
                        + "; datoteku treba kopirati u taj put na nodeu.");
            } else {
                converted = DATA_PREFIX + dir + ":" + rest;
                notes.add("Volumen " + v + " kontejnera " + c + " prepisan je u " + converted + ".");
            }
            out.add(converted);
            changed = true;
        }
        if (changed) {
            svc.put("volumes", out);
        }
    }

    /** Prvo slobodno ime {@code c}, {@code c-2}, {@code c-3}, ... pod ./_data/. */
    private static String freeDir(String c, Set<String> usedDirs) {
        String dir = c;
        for (int n = 2; !usedDirs.add(dir); n++) {
            dir = c + "-" + n;
        }
        return dir;
    }

    /**
     * Bind mount putanje (ne imenovani volumen) za koju se pretpostavlja da je datoteka. Čvor se na uvozu ne može
     * pogledati pa vrijedi pravilo po imenu: {@code .htpasswd} (točka samo na početku) je datoteka, {@code conf.d}
     * je direktorij, a ostalo s nastavkom (npr. {@code nginx.conf}) je datoteka.
     */
    private static boolean isFileSource(String source) {
        if (!source.startsWith(".") && !source.startsWith("/")) {
            return false;
        }
        String name = source.substring(source.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.endsWith(".d")) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        if (dot == 0) {
            return name.indexOf('.', 1) < 0; // skrivena datoteka bez drugog nastavka
        }
        return dot > 0 && dot < name.length() - 1;
    }

    @SuppressWarnings("unchecked")
    private static void addLimits(Map<String, Object> svc) {
        Map<String, Object> deploy = child(svc, "deploy");
        Map<String, Object> resources = child(deploy, "resources");
        Map<String, Object> limits = child(resources, "limits");
        limits.putIfAbsent("cpus", "1.0");
        limits.putIfAbsent("memory", "512M");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> child(Map<String, Object> parent, String key) {
        Object v = parent.get(key);
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    private static Map<String, String> readEnvironment(Object v) {
        Map<String, String> out = new LinkedHashMap<>();
        if (v instanceof Map<?, ?> m) {
            m.forEach((k, val) -> out.put(String.valueOf(k), val == null ? "" : String.valueOf(val)));
        } else if (v instanceof List<?> l) {
            for (Object o : l) {
                String s = String.valueOf(o);
                int eq = s.indexOf('=');
                if (eq > 0) {
                    out.put(s.substring(0, eq), s.substring(eq + 1));
                }
            }
        }
        return out;
    }

    /** Ciljni (container) port prvog objavljenog porta; null ako se ne može odrediti. */
    private static Integer firstTargetPort(Object ports) {
        if (!(ports instanceof List<?> l) || l.isEmpty()) {
            return null;
        }
        Object first = l.get(0);
        String target;
        if (first instanceof Map<?, ?> m) {
            target = String.valueOf(m.get("target"));
        } else {
            String s = String.valueOf(first);
            int slash = s.indexOf('/');
            if (slash >= 0) {
                s = s.substring(0, slash);
            }
            target = s.substring(s.lastIndexOf(':') + 1);
        }
        try {
            return Integer.valueOf(target.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
