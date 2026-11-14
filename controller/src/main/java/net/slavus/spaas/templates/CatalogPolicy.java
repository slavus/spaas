package net.slavus.spaas.templates;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.HostAccess;

/**
 * Dodatna pravila za predloške iz vanjskog kataloga (lanac opskrbe): predložak koji admin nije sam napisao ne smije
 * dobiti pristup hostu, a njegovi backup hookovi (izvode se kao root na nodeu, {@code BackupPlanner}) smiju samo
 * pokrenuti naredbu u kontejneru vlastitog servisa.
 *
 * <ul>
 *   <li>compose: {@link HostAccess#withPrivileges} ({@code privileged}, {@code cap_add}, {@code devices},
 *       {@code security_opt} osim {@code no-new-privileges}, {@code network_mode/pid/ipc/uts/userns_mode: host},
 *       {@code volumes_from}); bind mountove izvan {@code ./_data/} odbija već {@code ComposeValidator}</li>
 *   <li>hook: točno {@code docker compose exec -T [-u <korisnik>] <kontejner predloška> <argv...>}, riječi
 *       odvojene razmakom i bez ijednog znaka ljuske (navodnici, {@code ; | & $ ` > < ( ) * ? ~ #} i sl.)</li>
 * </ul>
 * Ugrađeni predlošci i vlastiti predlošci u repou (bez {@code .source.yml}) ne prolaze ova pravila.
 */
public final class CatalogPolicy {

    /** Riječ hooka: bez znakova koje ljuska tumači. */
    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9._:/=@%+,-]+");

    /** Oznaka hooka u pregledu (vendoranje, čarobnjak). */
    public static final String HOOK_NOTE = "izvršava se kao root na nodeu";

    private CatalogPolicy() {}

    /** Problemi predloška iz kataloga; {@code compose} je iscrtani compose predloška. */
    public static List<String> problems(Template t, ComposeFile compose) {
        List<String> out = new ArrayList<>();
        for (String c : compose.containers()) {
            for (String p : HostAccess.withPrivileges(compose, c)) {
                out.add(c + ": " + p + " nije dopušteno u predlošku iz kataloga (pristup hostu)");
            }
        }
        if (t.backup() != null) {
            hookProblems(t.backup().pre(), "pre", compose, out);
            hookProblems(t.backup().post(), "post", compose, out);
        }
        out.addAll(tlsReloadProblems(compose));
        return out;
    }

    private static void hookProblems(List<String> hooks, String which, ComposeFile compose, List<String> out) {
        if (hooks == null) return;
        for (String h : hooks) {
            String why = hookProblem(h, compose.containers());
            if (why != null) {
                out.add("backup." + which + " hook „" + h + "“ nije dopušten u predlošku iz kataloga (" + HOOK_NOTE
                        + "): " + why);
            }
        }
    }

    /** Null kad je hook dopušten, inače razlog. */
    public static String hookProblem(String hook, List<String> containers) {
        if (hook == null || hook.isBlank()) return "prazan hook";
        if (!hook.equals(hook.strip()) || hook.contains("  ") || hook.contains("\t") || hook.contains("\n")
                || hook.contains("\r")) {
            return "riječi moraju biti odvojene jednim razmakom";
        }
        String[] w = hook.split(" ");
        for (String word : w) {
            if (!WORD.matcher(word).matches()) return "riječ „" + word + "“ sadrži znak ljuske";
        }
        if (w.length < 5 || !w[0].equals("docker") || !w[1].equals("compose") || !w[2].equals("exec")
                || !w[3].equals("-T")) {
            return "dopušten je samo oblik docker compose exec -T [-u korisnik] <kontejner> <naredba>";
        }
        int i = 4;
        if (w[i].equals("-u") || w[i].equals("--user")) {
            i += 2;
        }
        if (i >= w.length) return "nedostaje kontejner";
        if (!containers.contains(w[i])) return "kontejner " + w[i] + " nije u compose.yml predloška";
        if (i + 1 >= w.length) return "nedostaje naredba";
        return null;
    }

    /**
     * Reload naredbe certifikata ({@code spaas.tls.reload}) u obliku hooka: {@code docker compose exec -T <kontejner>
     * <argv>}, iste provjere kao backup hookovi.
     */
    public static List<String> tlsReloadProblems(ComposeFile compose) {
        List<String> out = new ArrayList<>();
        for (String c : compose.containers()) {
            String raw = compose.labels(c).get(net.slavus.spaas.tls.TlsRequests.RELOAD);
            if (raw == null) continue;
            var r = net.slavus.spaas.tls.TlsRequests.parse(compose).stream().filter(t -> t.container().equals(c))
                    .findFirst();
            String why = r.isEmpty() || r.get().reload().isEmpty() ? "nije JSON lista riječi bez znakova ljuske"
                    : hookProblem("docker compose exec -T " + c + " " + String.join(" ", r.get().reload()),
                            compose.containers());
            if (why != null) {
                out.add(c + ": " + net.slavus.spaas.tls.TlsRequests.RELOAD + " nije dopušten u predlošku iz kataloga ("
                        + HOOK_NOTE + "): " + why);
            }
        }
        return out;
    }

    /** Hookovi predloška za pregled: {@code pre: <naredba>} i {@code post: <naredba>}. */
    public static List<String> hooks(Template t) {
        List<String> out = new ArrayList<>();
        if (t.backup() == null) return out;
        if (t.backup().pre() != null) t.backup().pre().forEach(h -> out.add("pre: " + h));
        if (t.backup().post() != null) t.backup().post().forEach(h -> out.add("post: " + h));
        return out;
    }
}
