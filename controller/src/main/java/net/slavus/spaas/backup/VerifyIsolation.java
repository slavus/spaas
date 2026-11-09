package net.slavus.spaas.backup;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;

/**
 * Pravila izolacije kopije za provjeru vraćanja ({@link VerifyService}): compose snimke nakon
 * {@link ComposeFile#isolatedCopy()} smije se podići uz original na istom nodeu samo ako ne dijeli ništa s
 * originalom ni s hostom, što projekt {@code <svc>-verify} sam ne mijenja.
 *
 * <p>Odbija se:
 * <ul>
 *   <li>{@code include} i {@code extends} (bilo koji oblik): compose ne bi bio potpuno opisan u kopiji</li>
 *   <li>volumen koji nije {@code ./_data/<sigurna putanja>:...} ni dopuštena vremenska zona (imenovani volumen,
 *       apsolutni bind mount, dugi oblik)</li>
 *   <li>{@code volumes}, {@code networks}, {@code configs} i {@code secrets} s {@code external} ili {@code name:},
 *       i {@code file:} izvan direktorija servisa</li>
 *   <li>{@code network_mode: host|container:...}, {@code pid|ipc|uts|userns_mode: host},
 *       {@code pid|ipc: container:...}, {@code volumes_from}, {@code privileged: true}, {@code devices}</li>
 *   <li>{@code env_file} izvan direktorija servisa</li>
 * </ul>
 */
final class VerifyIsolation {

    private static final Pattern SAFE_RELATIVE = Pattern.compile("^[A-Za-z0-9._/-]+\\z");

    private VerifyIsolation() {}

    static List<String> problems(ComposeFile c) {
        List<String> out = new ArrayList<>();
        if (c.hasTopLevel("include")) {
            out.add("include nije dopušten: kopija mora biti potpuno opisana u svom compose.yml");
        }
        for (String section : List.of("volumes", "networks", "configs", "secrets")) {
            for (Map.Entry<String, Map<String, Object>> e : c.definitions(section).entrySet()) {
                Map<String, Object> set = e.getValue();
                String what = section + " " + e.getKey();
                if (isTrue(set.get("external"))) {
                    out.add(what + " je vanjski (external): kopija bi ga dijelila s originalom");
                } else if (set.get("name") != null) {
                    out.add(what + " ima stalno ime (name: " + set.get("name") + "): kopija bi ga dijelila s"
                            + " originalom");
                }
                Object file = set.get("file");
                if (file != null && !safeRelative(file.toString())) {
                    out.add(what + " čita datoteku izvan direktorija servisa: " + file);
                }
            }
        }
        for (String k : c.containers()) {
            String where = " (kontejner " + k + ")";
            if (c.field(k, "extends") != null) {
                out.add("extends" + where + " nije dopušten: kopija mora biti potpuno opisana u svom compose.yml");
            }
            for (String v : c.volumes(k)) {
                if (!ComposeValidator.isAllowedHostBind(v) && !underData(v)) {
                    out.add("Volumen " + v + where + " nije bind mount pod ./_data/: kopija bi dijelila podatke s"
                            + " originalom ili hostom");
                }
            }
            String nm = c.field(k, "network_mode");
            if (nm != null && (nm.equals("host") || nm.startsWith("container:"))) {
                out.add("network_mode: " + nm + where + " nije izoliran od originala");
            }
            for (String key : List.of("pid", "ipc", "uts", "userns_mode")) {
                String v = c.field(k, key);
                if (v != null && (v.equals("host") || v.startsWith("container:"))) {
                    out.add(key + ": " + v + where + " nije izoliran od hosta ili originala");
                }
            }
            if (c.field(k, "volumes_from") != null) {
                out.add("volumes_from" + where + " bi kopiji dao tuđe volumene");
            }
            if (isTrue(c.field(k, "privileged"))) {
                out.add("privileged: true" + where + " nije dopušten u kopiji za provjeru");
            }
            if (c.field(k, "devices") != null) {
                out.add("devices" + where + " nisu dopušteni u kopiji za provjeru (uređaji hosta)");
            }
            for (String f : c.envFiles(k)) {
                if (!safeRelative(f)) {
                    out.add("env_file " + f + where + " je izvan direktorija servisa");
                }
            }
        }
        return out;
    }

    private static boolean underData(String v) {
        int colon = v.indexOf(':');
        if (!v.startsWith("./_data/") || colon < 0) {
            return false;
        }
        String source = v.substring("./_data/".length(), colon).replaceAll("/+$", "");
        return !source.isEmpty() && safeRelative(source);
    }

    /** Relativna putanja bez {@code .}, {@code ..} i praznih segmenata, samo sigurni znakovi. */
    private static boolean safeRelative(String p) {
        if (!SAFE_RELATIVE.matcher(p).matches() || p.startsWith("/")) {
            return false;
        }
        String rel = p.startsWith("./") ? p.substring(2) : p;
        for (String seg : rel.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && "true".equalsIgnoreCase(v.toString());
    }
}
