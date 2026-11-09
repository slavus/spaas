package net.slavus.spaas.adopt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Anonimni volumeni izvornih kontejnera (servis, put u kontejneru, ime volumena), zapisani prije zaustavljanja
 * izvornog projekta. Upravljani compose ih zamjenjuje bindom, a compose pri ponovnom stvaranju kontejnera nasljeđuje
 * mountove prethodnog kontejnera, pa bi povratak izvornom {@code up -d} dobio bind umjesto izvornog volumena.
 * Zato povratak piše compose override koji svaki takav put veže na zapisani volumen ({@code external}).
 */
record AnonVolumes(String service, String path, String volume) {

    /** Prvi redak override datoteke koju je napisao spaas (smije se prepisati pri idućem povratku). */
    static final String MARKER = "# spaas: povratak usklađivanja, anonimni volumeni izvornih kontejnera";

    private static final Pattern ANON_NAME = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DEFAULT_BASE = Pattern.compile("^((?:docker-)?compose)\\.(ya?ml)$");

    /** Izlaz {@code docker inspect -f} oblika {@code <servis> <ime>=<put> ...} po retku. */
    static final String INSPECT_FORMAT = "{{index .Config.Labels \"com.docker.compose.service\"}}"
            + "{{range .Mounts}}{{if eq .Type \"volume\"}} {{.Name}}={{.Destination}}{{end}}{{end}}";

    static List<AnonVolumes> parseInspect(String out) {
        List<AnonVolumes> result = new ArrayList<>();
        for (String line : out.split("\n")) {
            String[] t = line.strip().split(" ");
            if (t.length < 2 || t[0].isEmpty()) {
                continue;
            }
            for (int i = 1; i < t.length; i++) {
                int eq = t[i].indexOf('=');
                if (eq > 0 && ANON_NAME.matcher(t[i].substring(0, eq)).matches()) {
                    result.add(new AnonVolumes(t[0], t[i].substring(eq + 1), t[i].substring(0, eq)));
                }
            }
        }
        return result;
    }

    static String serialize(List<AnonVolumes> list) {
        StringBuilder sb = new StringBuilder();
        list.forEach(v -> sb.append(v.service).append('\t').append(v.path).append('\t').append(v.volume).append('\n'));
        return sb.toString();
    }

    static List<AnonVolumes> parse(String text) {
        List<AnonVolumes> result = new ArrayList<>();
        for (String line : text.split("\n")) {
            String[] t = line.split("\t");
            if (t.length == 3 && ANON_NAME.matcher(t[2]).matches()) {
                result.add(new AnonVolumes(t[0], t[1], t[2]));
            }
        }
        return result;
    }

    /** Override: {@code <servis>} dobiva {@code <volumen>:<put>}, a volumeni su vanjski ({@code external}). */
    static String overrideYaml(List<AnonVolumes> list) {
        StringBuilder sb = new StringBuilder(MARKER).append("\nservices:\n");
        List<String> services = list.stream().map(AnonVolumes::service).distinct().toList();
        for (String s : services) {
            sb.append("  ").append(yamlString(s)).append(":\n    volumes:\n");
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).service.equals(s)) {
                    sb.append("      - ").append(yamlString("spaas_anon_" + i + ":" + list.get(i).path)).append('\n');
                }
            }
        }
        sb.append("volumes:\n");
        for (int i = 0; i < list.size(); i++) {
            sb.append("  spaas_anon_").append(i).append(":\n    external: true\n    name: ")
                    .append(list.get(i).volume).append('\n');
        }
        return sb.toString();
    }

    /** Ime override datoteke koju compose sam učitava uz prvu izvornu datoteku, ili null (nestandardno ime). */
    static String autoOverrideName(List<String> composeFiles) {
        if (composeFiles.isEmpty()) {
            return null;
        }
        var m = DEFAULT_BASE.matcher(composeFiles.get(0));
        return m.matches() ? m.group(1) + ".override." + m.group(2) : null;
    }

    private static String yamlString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
