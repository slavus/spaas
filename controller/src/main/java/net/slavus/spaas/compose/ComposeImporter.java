package net.slavus.spaas.compose;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.EnvFile;

/** Prilagođava zalijepljeni compose pravilima iz spec 7. */
public final class ComposeImporter {

    private static final String DATA_PREFIX = "./_data/";

    private ComposeImporter() {}

    public static ImportResult importCompose(byte[] yaml, String serviceName) {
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

        EnvFile env = new EnvFile(List.of());
        for (String c : containers) {
            Map<String, Object> svc = f.service(c);

            if (!f.ports(c).isEmpty()) {
                svc.remove("ports");
                notes.add("Uklonjeni objavljeni portovi kontejnera " + c + ".");
            }

            convertVolumes(c, svc, f.volumes(c), notes);

            Map<String, String> envVars = readEnvironment(svc.get("environment"));
            if (svc.remove("environment") != null) {
                for (Map.Entry<String, String> e : envVars.entrySet()) {
                    env = env.with(e.getKey(), e.getValue());
                }
                notes.add("Varijable okoline kontejnera " + c + " premještene su u .env.");
            }

            List<String> nets = new ArrayList<>(List.of("internal"));
            if (c.equals(exposed)) {
                nets.add("edge");
            }
            if (!nets.equals(f.networks(c))) {
                svc.put("networks", nets);
                notes.add("Kontejner " + c + " postavljen je na mreže " + String.join(", ", nets) + ".");
            }

            if (!f.envFiles(c).contains(".env")) {
                svc.put("env_file", ".env");
                notes.add("Dodan env_file .env kontejneru " + c + ".");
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
        if (exposed != null) {
            nets.put("edge", new LinkedHashMap<>(Map.of("external", true)));
        }
        root.put("networks", nets);

        return new ImportResult(f.toYaml(), env, exposed, exposedPort, List.copyOf(notes));
    }

    private static void convertVolumes(String c, Map<String, Object> svc, List<String> volumes, List<String> notes) {
        if (volumes.isEmpty()) {
            return;
        }
        List<String> out = new ArrayList<>();
        int n = 0;
        boolean changed = false;
        for (String v : volumes) {
            if (v.startsWith(DATA_PREFIX) && v.contains(":")) {
                out.add(v);
                continue;
            }
            n++;
            String dir = n == 1 ? c : c + "-" + n;
            int colon = v.indexOf(':');
            String rest = colon < 0 ? v : v.substring(colon + 1);
            String converted = DATA_PREFIX + dir + ":" + rest;
            out.add(converted);
            changed = true;
            notes.add("Volumen " + v + " kontejnera " + c + " prepisan je u " + converted + ".");
        }
        if (changed) {
            svc.put("volumes", out);
        }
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
