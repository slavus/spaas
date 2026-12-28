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
    public static final String IMAGE_OUTDATED = "Caddy na gatewayu nema L4 modul";
    /** Početak greške kad je Caddy edgea ili sam edge zauzet (druga primjena, nadogradnja, operacija na nodeu). */
    public static final String BUSY = "Caddy na gatewayu je zauzet";
    /** Koliko {@code docker compose up --wait} čeka da rekreirani Caddy postane zdrav. */
    static final int WAIT_SECONDS = 60;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration UP_TIMEOUT = Duration.ofSeconds(WAIT_SECONDS + 60);
    /** Čekanje na bravu Caddyja izvan RepoLocka (druga primjena traje sekunde, rekreacija do dvije minute). */
    private static final Duration LOCK_WAIT = Duration.ofMinutes(3);
    /** {@code image: [registry/...]spaas/caddy[:tag]} ili {@code [registry/...]spaas-caddy[:tag]} u compose datoteci. */
    private static final Pattern SPAAS_IMAGE = Pattern.compile(
            "(?m)^\\s*image:\\s*[\"']?([^\\s\"'#]*/)?" + CaddyCompose.NAME + "([:@][^\\s\"'#]*)?[\"']?\\s*(#.*)?$");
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

    /** Kao {@link #apply(NodeExecutor, String, String, CaddyTarget, byte[], Map, boolean)} bez imena edgea, od korisnika. */
    public DeployResult apply(NodeExecutor edge, String basePath, CaddyTarget target, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        return apply(edge, null, basePath, target, caddyfile, confFiles, true);
    }

    /** Kao {@link #apply(NodeExecutor, String, String, CaddyTarget, byte[], Map, boolean)} bez imena edgea. */
    public DeployResult apply(NodeExecutor edge, String basePath, CaddyTarget target, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        return apply(edge, null, basePath, target, caddyfile, confFiles, userInitiated);
    }

    /**
     * Kad Caddyfile traži drugi skup L4 portova nego što ih compose objavljuje, compose se mijenja i Caddy rekreira
     * ({@code up -d --wait}: kratak prekid i za HTTP); ako u {@value #WAIT_SECONDS} s ne postane zdrav, vraćaju se
     * prethodni compose, Caddyfile i conf datoteke i stari Caddy se ponovno pokreće. Inače samo validacija i reload.
     * Caddy koji ne radi (ni vraćanje nije uspjelo) se najprije ponovno pokreće; automatski pokušaj uz odgodu.
     *
     * @param edgeNode ime edge noda za {@link NodeOps} (null: bez zauzimanja)
     * @param target spaas Caddy ili korisnikov kontejner ({@code ClusterConfig#caddyTarget()}); u korisnikovu se
     *     {@code caddyfile} zapisuje kao {@code spaas/sites.caddy}, a {@code confFiles} se ne koristi
     * @param confFiles datoteke iz {@code caddy/conf/} repoa po relativnom imenu ({@code ClusterState#caddyConfFiles()});
     *     vrijednost null briše tu datoteku na edgeu prije provjere (vraća se kad primjena ne uspije)
     * @param userInitiated false za automatski pokušaj (watcher): neuspjela promjena portova se ne ponavlja
     */
    public DeployResult apply(NodeExecutor edge, String edgeNode, String basePath, CaddyTarget target, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        return apply(edge, edgeNode, basePath, target, caddyfile, confFiles, userInitiated, null);
    }

    /**
     * Promjena okoline za {@link #applyRecreating}: {@code restoreEnv} vraća prijašnji {@code .env} (zove se prije
     * ponovnog pokretanja starog Caddyja), a {@code secrets} su upravo zapisane vrijednosti, koje se brišu iz loga i
     * greške rezultata (npr. caddy-dns/cloudflare ispisuje neispravan token u grešci provjere).
     */
    public record EnvChange(Runnable restoreEnv, java.util.Collection<String> secrets) {}

    /** Zamjena za tajnu u logu i greški. */
    public static final String REDACTED = "***";

    /**
     * Promjena okoline Caddyja ({@code <basePath>/<dir>/.env}, npr. DNS provider; pozivatelj ju je već zapisao):
     * kao {@link #apply(NodeExecutor, String, String, CaddyTarget, byte[], Map, boolean)} od korisnika, ali se Caddyfile
     * provjerava u novom kontejneru s novom okolinom ({@code docker compose run --rm --no-deps}, bez objave portova),
     * a Caddy se uvijek rekreira ({@code up -d --force-recreate --wait}; reload ne čita novu okolinu). Neuspjeh vraća
     * prethodni compose, Caddyfile i conf datoteke, a {@code env.restoreEnv} prijašnji {@code .env} prije ponovnog
     * pokretanja starog Caddyja. Log i greška rezultata su bez {@code env.secrets}.
     */
    public DeployResult applyRecreating(NodeExecutor edge, String edgeNode, String basePath, String dir,
            byte[] caddyfile, Map<String, byte[]> confFiles, EnvChange env) {
        DeployResult d = apply(edge, edgeNode, basePath, CaddyTarget.managed(dir), caddyfile, confFiles, true,
                java.util.Objects.requireNonNull(env));
        return new DeployResult(d.ok(), redact(d.log(), env.secrets()), redact(d.error(), env.secrets()), d.applied());
    }

    /**
     * Swarm: Caddy na overlayu {@code overlay} ({@code on}) ili bez njega. Compose dobiva (gubi) mrežu
     * ({@link CaddyCompose#withNetwork}), a kontejner koji radi se spaja ({@code docker network connect}) ili odspaja bez
     * rekreacije, pa HTTP ne prekida. Pod bravom Caddyja (kao promjena L4 portova); neuspjelo spajanje vraća stari
     * compose. Caddy koji nije spaas Caddy se ne dira.
     */
    public DeployResult setOverlay(NodeExecutor edge, String basePath, String dir, String overlay, boolean on) {
        String root = basePath + "/" + dir;
        String composeFile = root + "/compose.yml";
        ReentrantLock lock = EdgeCaddyState.lock(root);
        StringBuilder log = new StringBuilder();
        try {
            if (!lock.tryLock(LOCK_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                return new DeployResult(false, "", BUSY + ": u tijeku je druga primjena Caddyfilea ili nadogradnja");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeployResult(false, "", BUSY);
        }
        try {
            byte[] before = edge.read(composeFile).orElse(null);
            if (!isSpaasCaddy(before)) {
                return new DeployResult(false, "", NOT_TAKEN_OVER + ": " + composeFile + " ne pokreće spaas Caddy");
            }
            String text = new String(before, StandardCharsets.UTF_8);
            String next;
            try {
                next = CaddyCompose.withNetwork(text, overlay, on);
            } catch (IllegalArgumentException e) {
                return new DeployResult(false, "", e.getMessage());
            }
            if (!next.equals(text)) edge.write(composeFile, next.getBytes(StandardCharsets.UTF_8), "0644");
            String net = quote(overlay);
            String has = "docker inspect -f '{{json .NetworkSettings.Networks}}' \"$id\" | grep -q " + quote("\""
                    + overlay + "\"");
            ExecResult r = run(edge, "id=$(docker compose -f " + quote(composeFile) + " ps -q caddy) && [ -n \"$id\" ]"
                    + " && { " + (on ? has + " || docker network connect " + net + " \"$id\"; }"
                            : "! " + has + " || docker network disconnect " + net + " \"$id\"; }"), log);
            if (!r.ok()) {
                if (!next.equals(text)) edge.write(composeFile, before, "0644");
                return new DeployResult(false, log.toString(), "Caddy " + (on ? "nije spojen na" : "nije odspojen s")
                        + " mrež" + (on ? "u " : "e ") + overlay + ": " + output(r));
            }
            return new DeployResult(true, log.toString(), "");
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Swarm: doseže li Caddy na edgeu {@code host:port} preko overlaya ({@code nc -z} u kontejneru Caddyja, busybox iz
     * alpine baze), do {@code attempts} pokušaja. Null kad doseže, inače zadnja greška.
     */
    public static String reach(NodeExecutor edge, String basePath, String dir, String host, int port, int attempts,
            Duration delay) {
        String cmd = "docker compose -f " + quote(basePath + "/" + dir + "/compose.yml") + " exec -T caddy nc -z -w 5 "
                + quote(host) + " " + port;
        String last = null;
        for (int i = 0; i < attempts; i++) {
            ExecResult r = edge.exec(cmd, TIMEOUT);
            if (r.ok()) return null;
            last = output(r);
            if (i + 1 < attempts && !delay.isZero()) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return "Caddy ne doseže " + host + ":" + port + " preko overlaya: " + last;
    }

    /** Najkraća vrijednost koja se briše iz loga; kraće (npr. regija) nisu tajne, a brisale bi nevezan tekst. */
    public static final int REDACT_MIN_LENGTH = 4;

    /** {@code text} bez ijedne od {@code secrets} duljine barem {@value #REDACT_MIN_LENGTH} (dulje prve). */
    public static String redact(String text, java.util.Collection<String> secrets) {
        if (text == null || secrets == null) return text;
        String out = text;
        List<String> sorted = secrets.stream().filter(s -> s != null && s.length() >= REDACT_MIN_LENGTH)
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList();
        for (String s : sorted) out = out.replace(s, REDACTED);
        return out;
    }

    private DeployResult apply(NodeExecutor edge, String edgeNode, String basePath, CaddyTarget target, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated, EnvChange env) {
        // premještanje s nepoznatim stanjem commita: ruta servisa ostaje na izvoru, za svakog pisca Caddyfilea
        String pinned = MovePins.check(caddyfile);
        if (pinned != null) {
            return new DeployResult(false, "", pinned);
        }
        String root = basePath + "/" + target.dir();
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
            if (target.external()) {
                DeployResult r = ExternalCaddyApplier.apply(edge, root, target, caddyfile);
                EdgeCaddyState.applied(root, r.ok() ? sha256(caddyfile) : null);
                return r;
            }
            return applyLocked(edge, edgeNode, root, caddyfile, confFiles, userInitiated, env);
        } finally {
            lock.unlock();
        }
    }

    private DeployResult applyLocked(NodeExecutor edge, String edgeNode, String root, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated, EnvChange env) {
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
            if (!isSpaasCaddy(composeBytes)) {
                return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile
                        + " ne pokreće spaas Caddy; Caddyfile se primjenjuje nakon preuzimanja postojećeg Caddyja");
            }
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: "
                    + e.getMessage());
        }
        String composeText = new String(composeBytes, StandardCharsets.UTF_8);
        String sha = sha256(caddyfile);
        List<String> wantedPorts = new java.util.ArrayList<>(CaddyfileRenderer.l4Publishes(caddyfile));
        wantedPorts.sort(java.util.Comparator.<String>comparingInt(p -> Integer.parseInt(p.substring(0, p.indexOf(':'))))
                .thenComparing(p -> p));
        List<String> publishedPorts = CaddyCompose.l4Ports(composeText);
        String notice = "";
        if (!wantedPorts.isEmpty() && !CaddyCompose.hasL4(composeText)) {
            // stari image bez modula layer4: HTTP dio se i dalje primjenjuje, L4 slušatelji čekaju nadogradnju
            String image = CaddyCompose.image(composeText);
            Set<String> keys = new LinkedHashSet<>();
            wantedPorts.forEach(p -> keys.add(p.substring(p.indexOf(':') + 1)));
            EdgeCaddyState.markNoL4(root, image, keys);
            notice = IMAGE_OUTDATED + " (" + image + ", treba spaas Caddy " + CaddyCompose.L4_SINCE + " ili noviji): L4 "
                    + "slušatelji " + String.join(", ", keys) + " nisu primijenjeni, HTTP rute jesu; pokreni nadogradnju "
                    + "Caddyja na stranici Rute, pa se L4 rute primjenjuju";
            caddyfile = CaddyfileRenderer.withoutLayer4(caddyfile);
            wantedPorts = List.of();
        } else if (CaddyCompose.hasL4(composeText) || wantedPorts.isEmpty()) {
            EdgeCaddyState.clearNoL4(root);
        }
        DeployResult result = applyChecked(edge, edgeNode, root, caddyfile, confFiles, userInitiated, env, log,
                conf, next, current, composeFile, compose, composeBytes, composeText, wantedPorts, publishedPorts);
        EdgeCaddyState.applied(root, result.ok() ? sha : null);
        if (!result.ok()) return result;
        // sažetak bajtova koji su stvarno na edgeu (bez layer4 kad ga image nema): osnovica drifta Caddyja
        Map<String, String> applied = new LinkedHashMap<>();
        applied.put(CADDYFILE, sha256(caddyfile));
        confFiles.forEach((rel, bytes) -> {
            if (bytes != null) applied.put(CONF_PREFIX + rel, sha256(bytes));
        });
        return new DeployResult(true, result.log(), notice.isEmpty() ? result.error() : notice, applied);
    }

    /**
     * Ključ Caddyfilea u {@link DeployResult#applied()} (kao {@code caddy/Caddyfile} u gitu; na edgeu
     * {@code <root>/conf/Caddyfile}).
     */
    public static final String CADDYFILE = "Caddyfile";
    /** Prefiks conf datoteke u {@link DeployResult#applied()}: {@code conf/<rel>} ({@code caddy/conf/<rel>} u gitu). */
    public static final String CONF_PREFIX = "conf/";

    /** Pokreće li compose datoteka spaas Caddy ({@link CaddyCompose#NAME}; preuzet Caddy kojim spaas upravlja). */
    public static boolean isSpaasCaddy(byte[] compose) {
        return compose != null && SPAAS_IMAGE.matcher(new String(compose, StandardCharsets.UTF_8)).find();
    }

    private DeployResult applyChecked(NodeExecutor edge, String edgeNode, String root, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated, EnvChange env, StringBuilder log, String conf,
            String next, String current, String composeFile, String compose, byte[] composeBytes, String composeText,
            List<String> wantedPorts, List<String> publishedPorts) {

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

        // nova okolina (recreate) ide istim putem kao promjena portova: rekreacija s vraćanjem
        boolean recreate = env != null;
        boolean portChange = recreate
                || !new java.util.HashSet<>(wantedPorts).equals(new java.util.HashSet<>(publishedPorts));
        String attempt = portChange ? sha256(caddyfile) : null;
        if (portChange && !userInitiated && EdgeCaddyState.failedBefore(root, attempt)) {
            return new DeployResult(false, log.toString(), "Promjena L4 portova Caddyja (" + String.join(", ",
                    wantedPorts) + ") nije uspjela pri zadnjem pokušaju i ne ponavlja se automatski (svaki pokušaj "
                    + "rekreira Caddy); oslobodi port pa spremi rutu ponovno");
        }
        String newCompose = null;
        if (recreate && new java.util.HashSet<>(wantedPorts).equals(new java.util.HashSet<>(publishedPorts))) {
            newCompose = composeText; // samo nova okolina: compose ostaje
        } else if (portChange) {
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
                return new DeployResult(false, log.toString(), BUSY + ": na gatewayu " + edgeNode + " radi druga "
                        + "operacija (" + ops.busy(edgeNode).orElse("?") + "); promjena L4 portova čeka");
            }
        }
        try {
            return write(edge, root, conf, next, current, composeFile, compose, composeBytes, newCompose, attempt,
                    wantedPorts, publishedPorts, caddyfile, confFiles, env, log);
        } finally {
            if (claimed) ops.release(edgeNode);
        }
    }

    private DeployResult write(NodeExecutor edge, String root, String conf, String next, String current,
            String composeFile, String compose, byte[] composeBytes, String newCompose, String attempt,
            List<String> wantedPorts, List<String> publishedPorts, byte[] caddyfile, Map<String, byte[]> confFiles,
            EnvChange env, StringBuilder log) {
        boolean portChange = newCompose != null;
        // prijašnji sadržaj conf datoteka (prazno: nije postojala), da neispravna konfiguracija ne ostane na nodeu
        Map<String, Optional<byte[]>> previous = new LinkedHashMap<>();
        byte[] oldCaddyfile = null;
        try {
            if (portChange) {
                // vraćanje rekreacije treba stari Caddyfile; bez njega se rekreacija ne pokušava
                oldCaddyfile = edge.read(current).orElse(null);
                if (oldCaddyfile == null) {
                    return new DeployResult(false, log.toString(), "Na gatewayu nema " + current + ", pa se rekreacija "
                            + "Caddyja (" + (env != null ? "nova okolina" : "promjena L4 portova")
                            + ") ne bi mogla vratiti; ništa nije promijenjeno");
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
                if (e.getValue() == null) {
                    // datoteka koje nema u gitu (pregazivanje drifta): briše se prije provjere, vraća se uz neuspjeh
                    if (before.isEmpty()) continue;
                    previous.put(path, before);
                    ExecResult rm = run(edge, "rm -f " + quote(path), log);
                    if (!rm.ok()) {
                        restore(edge, previous, log);
                        return new DeployResult(false, log.toString(), output(rm));
                    }
                    continue;
                }
                if (before.isPresent() && java.util.Arrays.equals(before.get(), e.getValue())) continue;
                previous.put(path, before);
                edge.write(path, e.getValue(), "0644");
            }
            String secretError = writeProxySecret(edge, root, log);
            if (secretError != null) {
                restore(edge, previous, log);
                return new DeployResult(false, log.toString(), secretError);
            }
            edge.write(next, caddyfile, "0644");
        } catch (RuntimeException e) {
            restore(edge, previous, log);
            return new DeployResult(false, log.toString(), e.getMessage());
        }

        // nova okolina: provjera u jednokratnom kontejneru, koji je čita (exec bi vidio staru okolinu)
        String validate = (env != null ? "docker compose -f " + quote(composeFile) + " run --rm --no-deps -T caddy caddy "
                : compose) + "validate --config /etc/caddy/Caddyfile.new --adapter caddyfile";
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
                    attempt, added, env, log);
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

    /**
     * Tajna proxyja ({@link net.slavus.spaas.auth.ProxySecret}) u {@code <root>/_data/data/} (u Caddyju
     * {@code /data/spaas-proxy.secret}, 0600), kad se razlikuje od zapisane. Izvan {@code conf/}, pa je drift i
     * pregazivanje Caddyfilea ne diraju. Bez pokrenutog kontrolera (testovi) ništa. Vraća grešku ili null.
     */
    static String writeProxySecret(NodeExecutor edge, String root, StringBuilder log) {
        return writeProxySecret(edge, root, log, net.slavus.spaas.auth.ProxySecret.forCaddy());
    }

    static String writeProxySecret(NodeExecutor edge, String root, StringBuilder log, Optional<byte[]> secret) {
        if (secret.isEmpty()) return null;
        String path = root + "/" + net.slavus.spaas.auth.ProxySecret.EDGE_FILE;
        Optional<byte[]> before = edge.read(path);
        if (before.isPresent() && java.util.Arrays.equals(before.get(), secret.get())) return null;
        ExecResult mk = run(edge, "mkdir -p " + quote(path.substring(0, path.lastIndexOf('/'))), log);
        if (!mk.ok()) return "Tajna proxyja za Caddy nije zapisana: " + output(mk);
        edge.write(path, secret.get(), "0600");
        return null;
    }

    /** Prefiks privremenog direktorija provjere ({@link #validate}) unutar {@code <root>/conf}. */
    public static final String VALIDATE_DIR = ".spaas-validate-";
    /** {@code import /etc/caddy/...} u liniji: putanja koja u provjeri mora pokazivati na privremene kopije. */
    private static final Pattern IMPORT_ETC = Pattern.compile("(?m)^(\\s*import\\s+[\"'`]?)/etc/caddy/");
    /** Putanja privremenog direktorija u poruci Caddyja ({@code /etc/caddy/.spaas-validate-ab12/}). */
    private static final Pattern VALIDATE_PATH = Pattern.compile("(?:/[^\\s:'\"]*)?/" + Pattern.quote(VALIDATE_DIR)
            + "[0-9a-f]+/");

    /** Ishod {@link #validate}: konfiguracija valjana, Caddy ju je odbio, ili provjera nije mogla proći do Caddyja. */
    public enum ValidationKind { VALID, INVALID, UNAVAILABLE }

    /**
     * {@code message}: poruka Caddyja bez privremenih putanja ({@code INVALID}) ili razlog zašto provjera nije
     * izvršena ({@code UNAVAILABLE}: Caddy nije preuzet ili ne radi, greška edgea ili Dockera); null uz {@code VALID}.
     */
    public record Validation(ValidationKind kind, String message) {
        static final Validation OK = new Validation(ValidationKind.VALID, null);

        static Validation unavailable(String message) {
            return new Validation(ValidationKind.UNAVAILABLE, message);
        }
    }

    /**
     * Prvi redak izlaza naredbe provjere kad se u kontejneru stvarno pokrene {@code caddy validate}: bez njega
     * neuspjeh je {@code docker compose exec} (kontejner ne radi, Docker), a ne odbijena konfiguracija.
     */
    public static final String VALIDATE_RAN = "spaas-caddy-validate";
    /** Ostaci provjere starije od ovoga (prekinuta veza, ubijen kontroler) brišu se na početku sljedeće provjere. */
    static final int STALE_VALIDATE_MINUTES = 10;

    /**
     * {@code caddy validate} u Caddy kontejneru edgea nad cijelim {@code caddyfile} i {@code confFiles}, bez diranja
     * aktivne konfiguracije: sve ide u privremeni direktorij {@code <root>/conf/.spaas-validate-<id>/} (skriven, pa ga
     * glob {@code import *} aktivnog Caddyfilea ne vidi), koji se poslije uvijek briše; ostaci ranijih provjera
     * starijih od {@value #STALE_VALIDATE_MINUTES} min brišu se na početku. Relativni importi se razrješavaju prema
     * datoteci koja ih uvozi (https://caddyserver.com/docs/caddyfile/directives/import), a
     * {@code import /etc/caddy/...} se u kopiji preusmjerava u privremeni direktorij.
     *
     * <p>{@code INVALID} je samo odbijanje od samog Caddyja: naredba u kontejneru najprije ispisuje
     * {@value #VALIDATE_RAN}, pa neuspjeh bez te oznake (Caddy ne radi, {@code docker compose exec} nije uspio) i svaka
     * greška prije pokretanja (compose, privremeni direktorij, ime datoteke, edge) daje {@code UNAVAILABLE}.
     */
    public Validation validate(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        String root = basePath + "/" + dir;
        String composeFile = root + "/compose.yml";
        try {
            byte[] composeBytes = edge.read(composeFile).orElse(null);
            if (composeBytes == null
                    || !SPAAS_IMAGE.matcher(new String(composeBytes, StandardCharsets.UTF_8)).find()) {
                return Validation.unavailable(NOT_TAKEN_OVER + ": " + composeFile
                        + " ne pokreće spaas Caddy, pa se Caddyfile ne može provjeriti");
            }
        } catch (RuntimeException e) {
            return Validation.unavailable(NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: " + e.getMessage());
        }
        for (String rel : confFiles.keySet()) {
            if (!isSafeRelative(rel)) return Validation.unavailable("Neispravno ime datoteke u caddy/conf: " + rel);
        }
        byte[] id = new byte[6];
        new java.security.SecureRandom().nextBytes(id);
        String name = VALIDATE_DIR + java.util.HexFormat.of().formatHex(id);
        String hostDir = root + "/conf/" + name;
        String containerDir = "/etc/caddy/" + name;
        StringBuilder log = new StringBuilder();
        try {
            // najbolji pokušaj: neuspjelo čišćenje ne sprječava provjeru
            run(edge, sweepStale(root + "/conf"), log);
            Set<String> dirs = new LinkedHashSet<>();
            dirs.add(hostDir);
            for (String rel : confFiles.keySet()) {
                dirs.add(Path.of(hostDir, rel).getParent().toString());
            }
            ExecResult mk = run(edge, "mkdir -p " + String.join(" ", dirs.stream().map(d -> quote(d)).toList()), log);
            if (!mk.ok()) {
                return Validation.unavailable("Privremeni direktorij za provjeru nije stvoren: " + output(mk));
            }
            for (var e : confFiles.entrySet()) {
                edge.write(hostDir + "/" + e.getKey(), redirectImports(e.getValue(), containerDir), "0644");
            }
            edge.write(hostDir + "/Caddyfile", redirectImports(caddyfile, containerDir), "0644");
            ExecResult v = run(edge, "docker compose -f " + quote(composeFile) + " exec -T caddy sh -c "
                    + quote("echo " + VALIDATE_RAN + " && exec caddy validate --config " + containerDir
                            + "/Caddyfile --adapter caddyfile"), log);
            // izlaz 0 daje samo caddy validate koji je prošao (exec zamjenjuje ljusku)
            if (v.ok()) return Validation.OK;
            boolean ran = v.stdout().lines().findFirst().map(l -> l.strip().equals(VALIDATE_RAN)).orElse(false);
            String out = VALIDATE_PATH.matcher(output(withoutMarker(v))).replaceAll("");
            if (!ran) {
                return Validation.unavailable("Caddy na gatewayu nije pokrenuo provjeru (radi li kontejner caddy?): "
                        + (out.isEmpty() ? "izlaz " + v.exitCode() : out));
            }
            return new Validation(ValidationKind.INVALID, out.isEmpty() ? "caddy validate: izlaz " + v.exitCode()
                    : out);
        } catch (RuntimeException e) {
            return Validation.unavailable("Provjera Caddyfilea na gatewayu nije uspjela: " + e.getMessage());
        } finally {
            try {
                run(edge, "rm -rf " + quote(hostDir), log);
            } catch (RuntimeException e) {
                // privremeni direktorij je skriven i ne utječe na aktivnu konfiguraciju
            }
        }
    }

    /** Briše direktorije {@code .spaas-validate-*} u {@code conf} starije od {@value #STALE_VALIDATE_MINUTES} min. */
    static String sweepStale(String conf) {
        return "find " + quote(conf) + " -mindepth 1 -maxdepth 1 -type d -name " + quote(VALIDATE_DIR + "*")
                + " -mmin +" + STALE_VALIDATE_MINUTES + " -exec rm -rf {} +";
    }

    /** Izlaz bez prvog retka s oznakom {@link #VALIDATE_RAN}. */
    private static ExecResult withoutMarker(ExecResult r) {
        String out = r.stdout();
        if (out.lines().findFirst().map(l -> l.strip().equals(VALIDATE_RAN)).orElse(false)) {
            int nl = out.indexOf('\n');
            out = nl < 0 ? "" : out.substring(nl + 1);
        }
        return new ExecResult(r.exitCode(), out, r.stderr());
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
            Map<String, Optional<byte[]>> previous, String attempt, Set<String> added, EnvChange env,
            StringBuilder log) {
        // nova okolina: compose se ne mijenja, pa up bez --force-recreate ne bi nužno rekreirao kontejner
        String up = env != null ? up(composeFile).replace(" up -d ", " up -d --force-recreate ") : up(composeFile);
        String what = env != null ? "Caddy s novom okolinom (.env)" : "Caddy s novim L4 portovima";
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
            // stara okolina prije pokretanja starog Caddyja (inače stari Caddyfile dobiva varijable novog providera)
            if (env != null) env.restoreEnv().run();
            ExecResult u = run(edge, up, log, UP_TIMEOUT);
            running = u.ok();
            String restored = env != null ? "vraćen prethodni compose, Caddyfile, conf datoteke i .env"
                    : "vraćen prethodni compose, Caddyfile i conf datoteke";
            rollback = running ? restored + ", stari Caddy radi"
                    : restored + ", ali stari Caddy se nije pokrenuo: " + output(u)
                            + " (HTTP ne radi; kontroler ga ponovno pokreće; provjeri na gatewayu: docker compose -f "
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
        return new DeployResult(false, log.toString(), what + " nije postao zdrav u "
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

    /** sha256 (hex), kao u {@link DeployResult#applied()}. */
    public static String sha256(byte[] b) {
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
