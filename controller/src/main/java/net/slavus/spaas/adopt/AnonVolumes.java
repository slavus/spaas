package net.slavus.spaas.adopt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Anonimni volumeni izvornih kontejnera (servis, put u kontejneru, ime volumena), zapisani prije zaustavljanja
 * izvornog projekta. Upravljani compose ih zamjenjuje bindom, a compose pri ponovnom stvaranju kontejnera nasljeđuje
 * mountove prethodnog kontejnera, pa bi povratak izvornom {@code up -d} dobio bind umjesto izvornog volumena.
 * Zato povratak piše compose override koji svaki takav put veže na zapisani volumen ({@code external}).
 */
record AnonVolumes(String service, String path, String volume) {

    /** Prvi redak override datoteke koju je napisao spaas (smije se prepisati ili premjestiti). */
    static final String MARKER = "# spaas: povratak usklađivanja, anonimni volumeni izvornih kontejnera";

    /** Sva imena koja compose sam učitava kao override. */
    static final List<String> OVERRIDE_NAMES = List.of("compose.override.yml", "compose.override.yaml",
            "docker-compose.override.yml", "docker-compose.override.yaml");

    /** Zasebna datoteka kad se postojeći override ne smije dirati. */
    static final String SEPARATE_NAME = "compose.spaas-rollback.yml";

    private static final Pattern ANON_NAME = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DEFAULT_BASE = Pattern.compile("^((?:docker-)?compose)\\.(ya?ml)$");

    /**
     * Izlaz {@code docker inspect -f}: po kontejneru redak {@code <servis> TAB <oneoff> (TAB <ime>=<put>)*}.
     * Tabulator je razdjelnik da putovi s razmacima ostanu cijeli.
     */
    static final String INSPECT_FORMAT = "{{index .Config.Labels \"com.docker.compose.service\"}}{{\"\\t\"}}"
            + "{{index .Config.Labels \"com.docker.compose.oneoff\"}}"
            + "{{range .Mounts}}{{if eq .Type \"volume\"}}{{\"\\t\"}}{{.Name}}={{.Destination}}{{end}}{{end}}";

    /** Zapisi za override i napomene za log (npr. preskočeni servisi). */
    record Parsed(List<AnonVolumes> volumes, List<String> notes) {}

    /**
     * One-off kontejneri ({@code compose run}) se preskaču, jednaki zapisi (servis, put) spajaju. Servis čiji
     * kontejneri imaju različite volumene na istom putu (skalirane replike) ne dobiva nijedan zapis: nasljeđivanje
     * mountova prethodnog kontejnera ostaje kakvo jest.
     */
    static Parsed parseInspect(String out) {
        // servis -> put -> volumeni
        Map<String, Map<String, Set<String>>> byService = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            String[] t = line.split("\t", -1);
            if (t.length < 2 || t[0].isBlank()) {
                continue;
            }
            if (t[1].strip().equalsIgnoreCase("true")) {
                continue;
            }
            for (int i = 2; i < t.length; i++) {
                int eq = t[i].indexOf('=');
                if (eq > 0 && ANON_NAME.matcher(t[i].substring(0, eq)).matches()) {
                    byService.computeIfAbsent(t[0].strip(), k -> new LinkedHashMap<>())
                            .computeIfAbsent(t[i].substring(eq + 1), k -> new LinkedHashSet<>())
                            .add(t[i].substring(0, eq));
                }
            }
        }
        List<AnonVolumes> result = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        byService.forEach((service, paths) -> {
            boolean conflict = paths.values().stream().anyMatch(v -> v.size() > 1);
            if (conflict) {
                notes.add("servis " + service + " ima kontejnere s različitim anonimnim volumenima na istom putu"
                        + " (replike): anonimni volumeni tog servisa se ne vezuju");
                return;
            }
            paths.forEach((path, vols) -> result.add(new AnonVolumes(service, path, vols.iterator().next())));
        });
        return new Parsed(result, notes);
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

    /**
     * Uputa za ručno pokretanje: compose sam učitava override samo kad je jedina izvorna datoteka standardnog imena
     * i override ima njegovo ime; inače treba izričito {@code -f <izvorne datoteke> -f <override>}.
     */
    static String manualStartHint(List<String> composeFiles, String overridePath, boolean autoLoaded) {
        if (autoLoaded && composeFiles.size() == 1) {
            return "";
        }
        return "; za ručno pokretanje navedi izvorne compose datoteke i dodaj -f " + overridePath
                + " (compose ga sam ne učitava)";
    }

    /** Navodnici za YAML; {@code $} se udvostručuje jer compose interpolira i override. */
    private static String yamlString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "$$") + "\"";
    }
}
