package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;

/**
 * Primjenjuje Caddyfile na edge nodeu: prvo zapisuje dodatne datoteke iz {@code caddy/conf/} repoa, validira novu
 * datoteku, pa tek onda zamjenjuje staru i reloada. Sve je ispod {@code <basePath>/<dir>/}, a ništa se ne dira dok
 * {@code <basePath>/<dir>/compose.yml} ne pokreće image {@code spaas/caddy} (greška {@value #NOT_TAKEN_OVER}).
 *
 * <p>Brave: cijela primjena ide pod bravom Caddyja edgea ({@link EdgeCaddyState#lock}), koju drži i nadogradnja
 * imagea; promjena skupa L4 portova (rekreacija Caddyja) uz to zauzima {@link NodeOps} edgea. Pod RepoLockom se ni na
 * jednu ne čeka (redoslijed NodeOps → RepoLock): zauzeto daje grešku {@value #BUSY}, a pozivatelj ostavlja Caddy na
 * čekanju (watcher ponavlja).
 */
public final class CaddyApplier {

    /** Početak greške kad {@code <basePath>/<dir>} ne drži spaas Caddy (npr. korisnikov Caddy prije preuzimanja). */
    public static final String NOT_TAKEN_OVER = "Caddy nije preuzet";
    /** Početak greške kad Caddyfile traži L4, a edge pokreće stari image bez modula {@code layer4}. */
    public static final String IMAGE_OUTDATED = "Caddy na edgeu nema L4 modul";
    /** Početak greške kad je Caddy edgea ili sam edge zauzet (druga primjena, nadogradnja, operacija na nodeu). */
    public static final String BUSY = "Caddy na edgeu je zauzet";
    /** Koliko {@code docker compose up --wait} čeka da rekreirani Caddy postane zdrav. */
    static final int WAIT_SECONDS = 60;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration UP_TIMEOUT = Duration.ofSeconds(WAIT_SECONDS + 60);
    /** Čekanje na bravu Caddyja izvan RepoLocka (druga primjena traje sekunde, rekreacija do dvije minute). */
    private static final Duration LOCK_WAIT = Duration.ofMinutes(3);
    /** {@code image: [registry/...]spaas/caddy[:tag]} u compose datoteci. */
    private static final Pattern SPAAS_IMAGE = Pattern.compile(
            "(?m)^\\s*image:\\s*[\"']?([^\\s\"'#]*/)?spaas/caddy([:@][^\\s\"'#]*)?[\"']?\\s*(#.*)?$");
    /** Port iz Dockerove greške objave ({@code Bind for 0.0.0.0:636 failed}, {@code 0.0.0.0:636: address already…}). */
    private static final Pattern BIND_PORT = Pattern.compile("(?:[0-9.]+|\\[[0-9a-fA-F:]*\\]|::):([0-9]{1,5})");

    private final NodeOps ops;

    /** Bez {@link NodeOps}: promjena L4 portova ne zauzima edge (testovi, pozivatelj već drži edge). */
    public CaddyApplier() {
        this(null);
    }

    public CaddyApplier(NodeOps ops) {
        this.ops = ops;
    }

    /** Kao {@link #apply(NodeExecutor, String, String, String, byte[], Map, boolean)} bez imena edgea, od korisnika. */
    public DeployResult apply(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        return apply(edge, null, basePath, dir, caddyfile, confFiles, true);
    }

    /** Kao {@link #apply(NodeExecutor, String, String, String, byte[], Map, boolean)} bez imena edgea. */
    public DeployResult apply(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        return apply(edge, null, basePath, dir, caddyfile, confFiles, userInitiated);
    }

    /**
     * Kad Caddyfile traži drugi skup L4 portova nego što ih compose objavljuje, compose se mijenja i Caddy rekreira
     * ({@code up -d --wait}: kratak prekid i za HTTP); ako u {@value #WAIT_SECONDS} s ne postane zdrav, vraćaju se
     * prethodni compose, Caddyfile i conf datoteke i stari Caddy se ponovno pokreće. Inače samo validacija i reload.
     * Caddy koji ne radi (ni vraćanje nije uspjelo) se najprije ponovno pokreće; automatski pokušaj uz odgodu.
     *
     * @param edgeNode ime edge noda za {@link NodeOps} (null: bez zauzimanja)
     * @param dir direktorij spaas Caddyja ({@code ClusterConfig#caddyDir()})
     * @param confFiles datoteke iz {@code caddy/conf/} repoa po relativnom imenu ({@code ClusterState#caddyConfFiles()})
     * @param userInitiated false za automatski pokušaj (watcher): neuspjela promjena portova se ne ponavlja
     */
    public DeployResult apply(NodeExecutor edge, String edgeNode, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        String root = basePath + "/" + dir;
        ReentrantLock lock = EdgeCaddyState.lock(root);
        boolean got;
        try {
            got = RepoLock.heldByCurrentThread() ? lock.tryLock()
                    : lock.tryLock(LOCK_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            got = false;
        }
        if (!got) {
            return new DeployResult(false, "", BUSY + ": u tijeku je druga primjena Caddyfilea ili nadogradnja "
                    + "Caddyja; primjena čeka (watcher je ponavlja)");
        }
        try {
            return applyLocked(edge, edgeNode, root, caddyfile, confFiles, userInitiated);
        } finally {
            lock.unlock();
        }
    }

    private DeployResult applyLocked(NodeExecutor edge, String edgeNode, String root, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        String conf = root + "/conf";
        String next = conf + "/Caddyfile.new";
        String current = conf + "/Caddyfile";
        String composeFile = root + "/compose.yml";
        String compose = "docker compose -f " + quote(composeFile) + " exec -T caddy caddy ";
        StringBuilder log = new StringBuilder();

        // korisnikov Caddy (npr. /apps/caddy prije preuzimanja) se nikad ne dira
        byte[] composeBytes;
        try {
            composeBytes = edge.read(composeFile).orElse(null);
            boolean spaas = composeBytes != null
                    && SPAAS_IMAGE.matcher(new String(composeBytes, StandardCharsets.UTF_8)).find();
            if (!spaas) {
                return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile
                        + " ne pokreće spaas/caddy; Caddyfile se primjenjuje nakon preuzimanja postojećeg Caddyja");
            }
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: "
                    + e.getMessage());
        }
        String composeText = new String(composeBytes, StandardCharsets.UTF_8);
        List<String> wantedPorts = new java.util.ArrayList<>(CaddyfileRenderer.l4Publishes(caddyfile));
        wantedPorts.sort(java.util.Comparator.<String>comparingInt(p -> Integer.parseInt(p.substring(0, p.indexOf(':'))))
                .thenComparing(p -> p));
        List<String> publishedPorts = CaddyCompose.l4Ports(composeText);
        if (!wantedPorts.isEmpty() && !CaddyCompose.currentImage(composeText)) {
            return new DeployResult(false, log.toString(), IMAGE_OUTDATED + " (" + CaddyCompose.image(composeText)
                    + ", treba " + net.slavus.spaas.SpaasImages.CADDY + "): pokreni nadogradnju Caddyja na stranici "
                    + "Rute, pa se L4 rute primjenjuju");
        }

        // Caddy koji ne radi (ni vraćanje nije uspjelo): najprije trenutni compose, automatski uz odgodu
        EdgeCaddyState.Down down = EdgeCaddyState.down(root);
        if (down != null) {
            if (!userInitiated && !EdgeCaddyState.retryDue(down)) {
                return new DeployResult(false, log.toString(), "Caddy ne radi: " + down.message()
                        + "; sljedeći automatski pokušaj pokretanja nakon " + down.nextTry());
            }
            ExecResult u = run(edge, up(composeFile), log, UP_TIMEOUT);
            if (!u.ok()) {
                EdgeCaddyState.markDown(root, output(u));
                return new DeployResult(false, log.toString(), "Caddy ne radi ni nakon ponovnog pokretanja: "
                        + output(u));
            }
            EdgeCaddyState.markUp(root);
        }

        boolean portChange = !new java.util.HashSet<>(wantedPorts).equals(new java.util.HashSet<>(publishedPorts));
        String attempt = portChange ? sha256(caddyfile) : null;
        if (portChange && !userInitiated && EdgeCaddyState.failedBefore(root, attempt)) {
            return new DeployResult(false, log.toString(), "Promjena L4 portova Caddyja (" + String.join(", ",
                    wantedPorts) + ") nije uspjela pri zadnjem pokušaju i ne ponavlja se automatski (svaki pokušaj "
                    + "rekreira Caddy); oslobodi port pa spremi rutu ponovno");
        }
        String newCompose = null;
        if (portChange) {
            try {
                newCompose = CaddyCompose.withL4Ports(composeText, wantedPorts);
            } catch (IllegalArgumentException e) {
                return new DeployResult(false, log.toString(), e.getMessage());
            }
        }
        boolean claimed = false;
        if (portChange && ops != null && edgeNode != null && !ops.owns(edgeNode)) {
            try {
                if (RepoLock.heldByCurrentThread()) {
                    claimed = ops.tryClaim(edgeNode, "promjena L4 portova Caddyja");
                } else {
                    ops.claimWaiting(edgeNode, "promjena L4 portova Caddyja");
                    claimed = true;
                }
            } catch (NodeBusyException e) {
                claimed = false;
            }
            if (!claimed) {
                return new DeployResult(false, log.toString(), BUSY + ": na edge nodeu " + edgeNode + " radi druga "
                        + "operacija (" + ops.busy(edgeNode).orElse("?") + "); promjena L4 portova čeka");
            }
        }
        try {
            return write(edge, root, conf, next, current, composeFile, compose, composeBytes, newCompose, attempt,
                    wantedPorts, publishedPorts, caddyfile, confFiles, log);
        } finally {
            if (claimed) ops.release(edgeNode);
        }
    }

    private DeployResult write(NodeExecutor edge, String root, String conf, String next, String current,
            String composeFile, String compose, byte[] composeBytes, String newCompose, String attempt,
            List<String> wantedPorts, List<String> publishedPorts, byte[] caddyfile, Map<String, byte[]> confFiles,
            StringBuilder log) {
        boolean portChange = newCompose != null;
        // prijašnji sadržaj conf datoteka (prazno: nije postojala), da neispravna konfiguracija ne ostane na nodeu
        Map<String, Optional<byte[]>> previous = new LinkedHashMap<>();
        byte[] oldCaddyfile = null;
        try {
            if (portChange) {
                // vraćanje rekreacije treba stari Caddyfile; bez njega se rekreacija ne pokušava
                oldCaddyfile = edge.read(current).orElse(null);
                if (oldCaddyfile == null) {
                    return new DeployResult(false, log.toString(), "Na edgeu nema " + current + ", pa se promjena L4 "
                            + "portova (rekreacija Caddyja) ne bi mogla vratiti; ništa nije promijenjeno");
                }
            }
            Set<String> dirs = new LinkedHashSet<>();
            for (String rel : confFiles.keySet()) {
                if (!isSafeRelative(rel)) {
                    return new DeployResult(false, log.toString(), "Neispravno ime datoteke u caddy/conf: " + rel);
                }
                String parent = Path.of(conf, rel).getParent().toString();
                if (!parent.equals(conf)) dirs.add(parent);
            }
            if (!dirs.isEmpty()) {
                ExecResult mk = run(edge, "mkdir -p " + String.join(" ", dirs.stream().map(d -> quote(d)).toList()),
                        log);
                if (!mk.ok()) {
                    return new DeployResult(false, log.toString(), output(mk));
                }
            }
            for (var e : confFiles.entrySet()) {
                String path = conf + "/" + e.getKey();
                Optional<byte[]> before = edge.read(path);
                if (before.isPresent() && java.util.Arrays.equals(before.get(), e.getValue())) continue;
                previous.put(path, before);
                edge.write(path, e.getValue(), "0644");
            }
            edge.write(next, caddyfile, "0644");
        } catch (RuntimeException e) {
            restore(edge, previous, log);
            return new DeployResult(false, log.toString(), e.getMessage());
        }

        String validate = compose + "validate --config /etc/caddy/Caddyfile.new --adapter caddyfile";
        ExecResult v = run(edge, validate, log);
        if (!v.ok()) {
            run(edge, "rm -f " + quote(next), log);
            restore(edge, previous, log);
            return new DeployResult(false, log.toString(), "Caddyfile nije valjan: " + output(v));
        }

        if (portChange) {
            Set<String> added = new LinkedHashSet<>();
            for (String p : wantedPorts) {
                if (!publishedPorts.contains(p)) added.add(p.substring(p.indexOf(':') + 1));
            }
            return recreate(edge, root, composeFile, composeBytes, newCompose, next, current, oldCaddyfile, previous,
                    attempt, added, log);
        }
        ExecResult mv = run(edge, "mv " + quote(next) + " " + quote(current), log);
        if (!mv.ok()) {
            return new DeployResult(false, log.toString(), output(mv));
        }
        ExecResult reload = run(edge, compose + "reload --config /etc/caddy/Caddyfile --adapter caddyfile", log);
        if (!reload.ok()) {
            return new DeployResult(false, log.toString(), "Caddy reload nije uspio: " + output(reload));
        }
        return new DeployResult(true, log.toString(), "");
    }

    /** Prefiks privremenog direktorija provjere ({@link #validate}) unutar {@code <root>/conf}. */
    static final String VALIDATE_DIR = ".spaas-validate-";
    /** {@code import /etc/caddy/...} u liniji: putanja koja u provjeri mora pokazivati na privremene kopije. */
    private static final Pattern IMPORT_ETC = Pattern.compile("(?m)^(\\s*import\\s+[\"'`]?)/etc/caddy/");
    /** Putanja privremenog direktorija u poruci Caddyja ({@code /etc/caddy/.spaas-validate-ab12/}). */
    private static final Pattern VALIDATE_PATH = Pattern.compile("(?:/[^\\s:'\"]*)?/" + Pattern.quote(VALIDATE_DIR)
            + "[0-9a-f]+/");

    /**
     * {@code caddy validate} u Caddy kontejneru edgea nad cijelim {@code caddyfile} i {@code confFiles}, bez diranja
     * aktivne konfiguracije: sve ide u privremeni direktorij {@code <root>/conf/.spaas-validate-<id>/} (skriven, pa ga
     * glob {@code import *} aktivnog Caddyfilea ne vidi), koji se poslije uvijek briše. Relativni importi se
     * razrješavaju prema datoteci koja ih uvozi (https://caddyserver.com/docs/caddyfile/directives/import), a
     * {@code import /etc/caddy/...} se u kopiji preusmjerava u privremeni direktorij.
     *
     * @return null kad je konfiguracija valjana, inače poruka Caddyja bez privremenih putanja
     */
    public String validate(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        String root = basePath + "/" + dir;
        String composeFile = root + "/compose.yml";
        try {
            byte[] composeBytes = edge.read(composeFile).orElse(null);
            if (composeBytes == null
                    || !SPAAS_IMAGE.matcher(new String(composeBytes, StandardCharsets.UTF_8)).find()) {
                return NOT_TAKEN_OVER + ": " + composeFile + " ne pokreće spaas/caddy, pa se Caddyfile ne može provjeriti";
            }
        } catch (RuntimeException e) {
            return NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: " + e.getMessage();
        }
        byte[] id = new byte[6];
        new java.security.SecureRandom().nextBytes(id);
        String name = VALIDATE_DIR + java.util.HexFormat.of().formatHex(id);
        String hostDir = root + "/conf/" + name;
        String containerDir = "/etc/caddy/" + name;
        StringBuilder log = new StringBuilder();
        try {
            Set<String> dirs = new LinkedHashSet<>();
            dirs.add(hostDir);
            for (String rel : confFiles.keySet()) {
                if (!isSafeRelative(rel)) return "Neispravno ime datoteke u caddy/conf: " + rel;
                String parent = Path.of(hostDir, rel).getParent().toString();
                dirs.add(parent);
            }
            ExecResult mk = run(edge, "mkdir -p " + String.join(" ", dirs.stream().map(d -> quote(d)).toList()), log);
            if (!mk.ok()) return "Privremeni direktorij za provjeru nije stvoren: " + output(mk);
            for (var e : confFiles.entrySet()) {
                edge.write(hostDir + "/" + e.getKey(), redirectImports(e.getValue(), containerDir), "0644");
            }
            edge.write(hostDir + "/Caddyfile", redirectImports(caddyfile, containerDir), "0644");
            ExecResult v = run(edge, "docker compose -f " + quote(composeFile) + " exec -T caddy caddy validate --config "
                    + containerDir + "/Caddyfile --adapter caddyfile", log);
            return v.ok() ? null : VALIDATE_PATH.matcher(output(v)).replaceAll("");
        } catch (RuntimeException e) {
            return "Provjera Caddyfilea na edgeu nije uspjela: " + e.getMessage();
        } finally {
            try {
                run(edge, "rm -rf " + quote(hostDir), log);
            } catch (RuntimeException e) {
                // privremeni direktorij je skriven i ne utječe na aktivnu konfiguraciju
            }
        }
    }

    /**
     * {@code import /etc/caddy/<x>} → {@code import <dir>/<x>} (samo za kopiju koja se provjerava); datoteka koja nije
     * UTF-8 tekst (npr. binarna) ide bajt po bajt.
     */
    private static byte[] redirectImports(byte[] text, String dir) {
        String s = new String(text, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(s.getBytes(StandardCharsets.UTF_8), text)) return text;
        return IMPORT_ETC.matcher(s).replaceAll("$1" + Matcher.quoteReplacement(dir + "/"))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** {@code up -d} spaas Caddyja: image se nikad ne povlači s registryja, čeka se zdrav kontejner. */
    static String up(String composeFile) {
        return "docker compose -f " + quote(composeFile) + " up -d --pull never --wait --wait-timeout "
                + WAIT_SECONDS + " caddy";
    }

    /**
     * Novi skup L4 portova: novi Caddyfile i compose, {@code up -d --pull never --wait} (rekreira Caddy, koji pri
     * pokretanju čita novi Caddyfile). Neuspjeh vraća stari compose, Caddyfile i conf datoteke i ponovno pokreće
     * stari Caddy. Port koji Docker nije mogao objaviti ({@code added}) se pamti: sljedeći Caddyfile je bez njega.
     * Ako se ni stari Caddy ne pokrene, Caddy je „ne radi“ (kritična pažnja), a neuspjela promjena se ne pamti.
     */
    private DeployResult recreate(NodeExecutor edge, String root, String composeFile, byte[] oldCompose,
            String newCompose, String next, String current, byte[] oldCaddyfile,
            Map<String, Optional<byte[]>> previous, String attempt, Set<String> added, StringBuilder log) {
        String up = up(composeFile);
        String error;
        try {
            ExecResult mv = run(edge, "mv " + quote(next) + " " + quote(current), log);
            if (!mv.ok()) {
                restore(edge, previous, log);
                return new DeployResult(false, log.toString(), output(mv));
            }
            edge.write(composeFile, newCompose.getBytes(StandardCharsets.UTF_8), "0644");
            ExecResult u = run(edge, up, log, UP_TIMEOUT);
            if (u.ok()) {
                EdgeCaddyState.portChangeDone(root);
                return new DeployResult(true, log.toString(), "");
            }
            error = output(u);
        } catch (RuntimeException e) {
            error = e.getMessage();
        }
        String rollback;
        boolean running = false;
        try {
            edge.write(composeFile, oldCompose, "0644");
            edge.write(current, oldCaddyfile, "0644");
            restore(edge, previous, log);
            ExecResult u = run(edge, up, log, UP_TIMEOUT);
            running = u.ok();
            rollback = running ? "vraćen prethodni compose, Caddyfile i conf datoteke, stari Caddy radi"
                    : "vraćen prethodni compose i Caddyfile, ali stari Caddy se nije pokrenuo: " + output(u)
                            + " (HTTP ne radi; kontroler ga ponovno pokreće; provjeri na edgeu: docker compose -f "
                            + composeFile + " ps)";
        } catch (RuntimeException e) {
            rollback = "vraćanje prethodnog stanja nije uspjelo, stari Caddy se nije pokrenuo: " + e.getMessage();
        }
        if (running) {
            EdgeCaddyState.portChangeFailed(root, attempt);
            Set<String> bad = unbindable(error, added);
            if (!bad.isEmpty()) EdgeCaddyState.markUnbindable(bad, error);
        } else {
            EdgeCaddyState.markDown(root, rollback);
        }
        return new DeployResult(false, log.toString(), "Caddy s novim L4 portovima nije postao zdrav u "
                + WAIT_SECONDS + " s: " + error + "; " + rollback);
    }

    /**
     * Dodani L4 ključevi koje Docker nije mogao objaviti: port iz poruke o zauzetom portu, ili svi dodani kad se iz
     * poruke ne vidi koji; prazno kad greška nije objava porta.
     */
    static Set<String> unbindable(String error, Set<String> added) {
        String e = error == null ? "" : error.toLowerCase(java.util.Locale.ROOT);
        if (!(e.contains("already allocated") || e.contains("address already in use") || e.contains("bind"))) {
            return Set.of();
        }
        Set<String> ports = new LinkedHashSet<>();
        Matcher m = BIND_PORT.matcher(error);
        while (m.find()) ports.add(m.group(1));
        Set<String> out = new LinkedHashSet<>();
        for (String k : added) {
            if (ports.contains(k.substring(0, k.indexOf('/')))) out.add(k);
        }
        return out.isEmpty() ? added : out;
    }

    private static String sha256(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Vraća conf datoteke na sadržaj prije ove primjene; nove se brišu. */
    private static void restore(NodeExecutor edge, Map<String, Optional<byte[]>> previous, StringBuilder log) {
        previous.forEach((path, before) -> {
            try {
                if (before.isPresent()) {
                    edge.write(path, before.get(), "0644");
                } else {
                    run(edge, "rm -f " + quote(path), log);
                }
            } catch (RuntimeException e) {
                log.append("vraćanje ").append(path).append(" nije uspjelo: ").append(e.getMessage()).append('\n');
            }
        });
    }

    /** Relativno ime bez {@code ..}, koje ne smije zamijeniti sam Caddyfile. */
    private static boolean isSafeRelative(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\\")) return false;
        List<String> parts = List.of(rel.split("/"));
        return !parts.contains("..") && !parts.contains(".") && !parts.contains("")
                && !rel.equals("Caddyfile") && !rel.equals("Caddyfile.new");
    }

    private static ExecResult run(NodeExecutor ex, String cmd, StringBuilder log) {
        return run(ex, cmd, log, TIMEOUT);
    }

    private static ExecResult run(NodeExecutor ex, String cmd, StringBuilder log, Duration timeout) {
        ExecResult r = ex.exec(cmd, timeout);
        log.append("$ ").append(cmd).append('\n').append(r.stdout()).append(r.stderr());
        if (!log.isEmpty() && log.charAt(log.length() - 1) != '\n') {
            log.append('\n');
        }
        return r;
    }

    private static String output(ExecResult r) {
        String err = r.stderr().trim();
        return err.isEmpty() ? r.stdout().trim() : err;
    }
}
