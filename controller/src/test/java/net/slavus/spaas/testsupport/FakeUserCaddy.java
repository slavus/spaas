package net.slavus.spaas.testsupport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.node.ExecResult;

/**
 * Lažni korisnikov Caddy iza {@link RecordingExecutor}: odgovara na {@code docker inspect}, {@code caddy
 * adapt|validate|reload} i čitanje konfiguracije koja radi. „Caddyfile“ je popis {@link #sites} uz import
 * {@code spaas/sites.caddy} iz memorije izvršitelja; dvostruka stranica je greška kao u pravom Caddyju.
 */
public final class FakeUserCaddy {

    public static final String NAME = "moj-caddy";
    public static final String CONF = "/srv/proxy/conf";
    /** Tekst u {@code sites.caddy} na kojem Caddy javlja grešku. */
    public static final String BROKEN = "NEISPRAVNO";
    /** Tajna iz korisnikova Caddyfilea: Caddy je citira u svakoj grešci. */
    public static final String SECRET = "tajna-iz-caddyfilea";

    private static final java.util.regex.Pattern SPAAS_DIR = java.util.regex.Pattern.compile(
            "^op=(read|write) conf=(\\S+) name=([a-z.]+)(?: mode=([0-7]+) uid=(\\d*))?");

    public final RecordingExecutor ex;
    /** Izvodi se prije svakog {@code caddy adapt} (npr. primjena koja se dogodi usred čitanja). */
    public volatile Runnable beforeAdapt = () -> {};
    /** Izvodi se prije svakog {@code caddy validate}. */
    public volatile Runnable beforeValidate = () -> {};
    /** Izvodi se nakon svakog uspješnog {@code caddy reload}. */
    public volatile Runnable afterReload = () -> {};
    /** Zapis u {@code spaas/} baca (prekinuta veza). */
    public volatile boolean dropWrites;
    /** Stranice korisnikova Caddyfilea na disku. */
    public final List<String> sites = new ArrayList<>(List.of("moja.example.hr"));
    /** Dodatni JSON ruta (npr. upstreami za usklađivanje), ubačen u {@code apps.http}. */
    public volatile String extra = "";
    public volatile boolean exists = true;
    public volatile boolean running = true;
    public volatile boolean imports = true;
    public volatile boolean adminUp = true;
    public volatile boolean reloadFails;
    /** Greška u korisnikovu dijelu (npr. {@code /etc/caddy/Caddyfile:7}), null kad je ispravan. */
    public volatile String userError;
    public volatile String mounts = "[{\"Type\":\"bind\",\"Source\":\"" + CONF + "\",\"Destination\":\"/etc/caddy\"}]";
    public volatile List<String> networks = List.of("edge");
    public volatile String networkMode = "proxy_default";
    public volatile String labels = "{}";
    /** Konfiguracija zadnjeg uspješnog učitavanja. */
    public volatile String loaded;

    public FakeUserCaddy() {
        this(new RecordingExecutor());
    }

    public FakeUserCaddy(RecordingExecutor ex) {
        this.ex = ex;
        ex.when(c -> c.startsWith("docker inspect --type container"), this::inspect);
        ex.when(c -> c.startsWith("docker ps -a "), () -> ok(exists ? NAME + "\n" : ""));
        ex.when(c -> c.startsWith("stat -c %u /proc/"), () -> ok("1000\n"));
        ex.whenStdin(c -> SPAAS_DIR.matcher(c).find(), this::spaasDir);
        ex.when(c -> c.contains(" caddy adapt "), () -> {
            beforeAdapt.run();
            return check(true);
        });
        ex.when(c -> c.contains(" caddy validate "), () -> {
            beforeValidate.run();
            return check(false);
        });
        ex.when(c -> c.contains(" caddy reload "), () -> {
            ExecResult r = check(true);
            if (!r.ok()) return r;
            if (reloadFails) return error("sending configuration to instance: " + SECRET);
            loaded = r.stdout();
            afterReload.run();
            return ok("");
        });
        ex.when(c -> c.contains("127.0.0.1:2019/config/"), () -> adminUp ? ok(running()) : error("refused " + SECRET));
        loaded = null;
    }

    /** Čitanje i zapis {@code SpaasDir}; zapis je i događaj u {@code writes()}. */
    private ExecResult spaasDir(String command, byte[] stdin) {
        var m = SPAAS_DIR.matcher(command);
        if (!m.find()) throw new AssertionError(command);
        String path = m.group(2) + "/spaas/" + m.group(3);
        if (dropWrites && m.group(1).equals("write")) throw new IllegalStateException("veza prekinuta");
        if (m.group(1).equals("write")) {
            ex.write(path, stdin, m.group(4));
            return ok("");
        }
        byte[] f = ex.paths().contains(path) ? ex.peek(path) : null;
        return f == null ? new ExecResult(44, "", "") : ok(new String(f, StandardCharsets.UTF_8));
    }

    /** spaas datoteke kakve ostavi uključivanje, učitane u Caddy. */
    public FakeUserCaddy enabled() {
        ex.seed(CONF + "/spaas/sites.caddy", CaddyfileRenderer.emptyExternal());
        ex.seed(CONF + "/spaas/global.caddy", CaddyfileRenderer.emptyExternal());
        loaded = check(true).stdout();
        return this;
    }

    public byte[] file(String name) {
        // bez traga u reads()
        return ex.paths().contains(CONF + "/spaas/" + name) ? ex.peek(CONF + "/spaas/" + name) : null;
    }

    /** Domene spaasovih stranica na disku. */
    public List<String> spaasDomains() {
        byte[] f = file("sites.caddy");
        return f == null ? List.of() : CaddyfileRenderer.siteDomains(f);
    }

    /** Konfiguracija s diska, kao da ju je korisnik upravo učitao. */
    public String adapted() {
        return check(true).stdout();
    }

    private String running() {
        return loaded == null ? "{}" : loaded;
    }

    private ExecResult inspect() {
        if (!exists) return error("No such container");
        return ok("{\"name\":\"/" + NAME + "\",\"image\":\"moj/caddy:1\",\"running\":" + running + ",\"pid\":" + (running ? 77 : 0) + ",\"mounts\":"
                + mounts + ",\"networks\":{" + networks.stream().map(n -> "\"" + n + "\":{}")
                        .collect(Collectors.joining(",")) + "},\"networkMode\":\"" + networkMode + "\",\"labels\":"
                + labels + "}");
    }

    private ExecResult check(boolean print) {
        if (!running) return error("container is not running");
        if (userError != null) return error("Error: " + userError + ": unexpected " + SECRET);
        List<String> all = new ArrayList<>(sites);
        if (imports) {
            byte[] f = file("sites.caddy");
            if (f == null) return error("Error: File to import not found: spaas/sites.caddy, at /etc/caddy/Caddyfile:1");
            if (new String(f, StandardCharsets.UTF_8).contains(BROKEN)) {
                return error("Error: /etc/caddy/spaas/sites.caddy:3: unrecognized " + SECRET);
            }
            all.addAll(CaddyfileRenderer.siteDomains(f));
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String s : all) {
            if (!seen.add(s.toLowerCase(Locale.ROOT))) {
                return error("Error: adapting config using caddyfile: ambiguous site definition: " + s);
            }
        }
        if (!print) return ok("Valid configuration");
        return ok("{\"apps\":{\"http\":{\"servers\":{\"srv0\":{\"routes\":[" + seen.stream()
                .map(h -> "{\"match\":[{\"host\":[\"" + h.replaceFirst("^https?://", "") + "\"]}]}")
                .collect(Collectors.joining(",")) + "]}}" + extra + "}}}");
    }

    private static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    private static ExecResult error(String err) {
        return new ExecResult(1, "", err);
    }
}
