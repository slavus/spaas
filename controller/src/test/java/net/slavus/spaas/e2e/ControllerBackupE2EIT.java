package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.PasswordHasher;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.backup.ControllerBackupService;
import net.slavus.spaas.backup.ResticProcess;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * Backup kontrolera na pravom rest-serveru i vraćanje po vodiču ({@code docs/guide/manual-operation.md}, „Restoring
 * the controller after losing the gateway“): backup {@code spaas.db} i {@code keys/} kroz
 * {@link ControllerBackupService} (restic 0.18.1 kao u imageu kontrolera, kroz omotač u testnoj mreži), brisanje
 * stanja i ključeva, pa vraćanje samo s gitom i recovery ključem (dešifriranje {@code _controller.age} i
 * {@code backup-admin.age}, pa doslovno ostatak shell bloka iz vodiča: {@code set -a; . ./target.env},
 * {@code RESTIC_PASSWORD_FILE}, {@code restic restore latest --tag controller}). Nakon vraćanja lokalni korisnik
 * prolazi provjeru lozinke, TOTP tajna se otvara vraćenim {@code totp.key}, a vraćeni ključ klastera dešifrira tajne
 * iz gita.
 *
 * <p>Poznata praznina (prihvaćena): test ne pokreće kontroler (Quarkus, Flyway, prijava kroz HTTP) na vraćenim
 * datotekama; to se provjerava ručno na pravom poslužitelju.
 *
 * <p>Sve što test stvori nosi labelu {@value #LABEL_KEY}={@value #LABEL_VALUE} (mreža, rest-server, jednokratni
 * kontejneri restica) i briše se na kraju; nikad {@code prune}.
 */
class ControllerBackupE2EIT {

    static final String LABEL_KEY = "spaas.e2e";
    static final String LABEL_VALUE = "controller-backup";
    /** Podmreža testne mreže ({@code -Dspaas.e2e.subnet=...} kad se sudara s postojećom). */
    static final String SUBNET = "10.251.77.0/24";
    private static final String REST_IMAGE = "restic/rest-server:0.13.0";
    private static final String RESTIC_IMAGE =
            "restic/restic:0.18.1@sha256:39d9072fb5651c80d75c7a811612eb60b4c06b32ffe87c2e9f3c7222e1797e76";
    private static final String ADMIN_USER = "spaas-admin";
    private static final String ADMIN_PASSWORD = "rest-admin-tajna-4e7a19c2";
    private static final String USER = "ana";
    private static final char[] USER_PASSWORD = "lozinka-ane-1234567".toCharArray();
    private static final byte[] TOTP_SECRET = "JBSWY3DPEHPK3PXP".getBytes(StandardCharsets.US_ASCII);

    @TempDir static Path tmp;
    private static Network network;
    private static GenericContainer<?> rest;
    private static String uid;

    @BeforeAll
    static void start() throws Exception {
        uid = run(List.of("id", "-u"), Map.of()).strip() + ":" + run(List.of("id", "-g"), Map.of()).strip();
        network = Network.builder()
                // izričita podmreža: na računalu s mnogo docker mreža zadani skupovi adresa mogu biti potrošeni
                .createNetworkCmdModifier(c -> c.withLabels(Map.of(LABEL_KEY, LABEL_VALUE))
                        .withIpam(new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                                new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(
                                        System.getProperty("spaas.e2e.subnet", SUBNET)))))
                .build();
        rest = new GenericContainer<>(REST_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("rest")
                .withLabel(LABEL_KEY, LABEL_VALUE)
                .withExposedPorts(8000)
                .withCreateContainerCmdModifier(c -> c.withEntrypoint("sh", "-c",
                        "touch \"$PASSWORD_FILE\" && create_user " + ADMIN_USER + " " + ADMIN_PASSWORD
                                + " && exec /entrypoint.sh"))
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
        rest.start();
        // pull samo kad image nije lokalno (bez mreže prema registryju test i dalje radi)
        if (new ProcessBuilder("docker", "image", "inspect", RESTIC_IMAGE).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() != 0) {
            run(List.of("docker", "pull", "-q", RESTIC_IMAGE), Map.of());
        }
    }

    @AfterAll
    static void stop() {
        try {
            if (rest != null) {
                rest.stop();
            }
        } finally {
            if (network != null) {
                network.close();
            }
        }
    }

    @Test
    void backupWipeAndRestoreByGuideWithRecoveryKey() throws Exception {
        AgeKeys.KeyPair cluster = AgeKeys.generate();
        AgeKeys.KeyPair recovery = AgeKeys.generate();
        JaggedAgeCrypto crypto = new JaggedAgeCrypto();
        String remote = seedRepo(cluster, recovery, crypto);
        JGitStore git = new JGitStore(tmp.resolve("work"), remote, null);
        git.fetchAndFastForward();

        // stanje kontrolera: ključevi i baza s lokalnim korisnikom (lozinka i TOTP)
        Path data = Files.createDirectories(tmp.resolve("apps/spaas/_data"));
        Path state = Files.createDirectories(data.resolve("state"));
        Path keys = Files.createDirectories(data.resolve("keys"));
        AgeKeys.save(keys.resolve("age.key"), cluster.identity());
        Files.writeString(keys.resolve("id_ed25519"), "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n");
        SQLiteDataSource ds = TestDb.create(state.resolve("spaas.db"));
        UserStore users = new UserStore(ds);
        users.create(USER, USER_PASSWORD);
        Object totpKey = totpKey(keys);
        byte[] sealed = (byte[]) totpKey.getClass().getMethod("seal", byte[].class).invoke(totpKey, TOTP_SECRET);
        assertTrue(users.enableTotp(USER, sealed, 0));
        Map<String, byte[]> originalKeys = files(keys);

        // 1. backup kontrolera (kao dnevni raspored), restic u testnoj mreži
        ControllerBackupService backup = new ControllerBackupService(git, ds, crypto, cluster::identity,
                new ResticProcess(resticWrapper(), state), new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                }, new JobService(new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                }), state, keys, Instant::now, ZoneOffset.UTC);
        ControllerBackupService.Result r = backup.run(ControllerBackupService.Trigger.MANUAL, null, "e2e");
        assertTrue(r.ok(), r + " / " + backup.status());
        assertNotNull(r.snapshotId());
        assertEquals(r.snapshotId(), backup.status().snapshotId());
        assertTrue(backup.attention().isEmpty(), backup.attention().toString());
        // ništa privremeno ne ostaje pod state/
        try (Stream<Path> s = Files.list(state)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith("controller-backup.")));
        }

        // 2. gubitak gatewaya: nema ni stanja ni ključeva
        deleteTree(data);
        assertFalse(Files.exists(data));

        // 3. vodič: klon repoa, recovery ključem dešifrirati lozinku i vjerodajnice, restic restore
        Path guide = Files.createDirectories(tmp.resolve("guide"));
        Path clone = guide.resolve("cluster");
        Git.cloneRepository().setURI(remote).setDirectory(clone.toFile()).call().close();
        // „age -d -i recovery.key …“ (age nije u testu; isti format, isti primatelj): restic.pass i target.env
        byte[] pass = crypto.decrypt(Files.readAllBytes(clone.resolve("secrets/restic/_controller.age")),
                recovery.identity());
        Path passFile = clone.resolve("restic.pass");
        Files.write(passFile, pass);
        Path envFile = clone.resolve("target.env");
        Files.write(envFile, crypto.decrypt(Files.readAllBytes(clone.resolve("secrets/backup-admin.age")),
                recovery.identity()));
        for (Path f : List.of(passFile, envFile)) {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        }
        // ostatak bloka iz vodiča doslovno (sh u imageu restica): set -a; . ./target.env; RESTIC_PASSWORD_FILE; restore
        String out = guideShell(clone, guideSteps("rest:http://rest:8000"));
        assertTrue(out.contains(r.snapshotId().substring(0, 8)), out);
        Path restore = clone.resolve("controller");

        // kopija na novi gateway prije prvog starta kontrolera
        Path newState = Files.createDirectories(data.resolve("state"));
        Path newKeys = Files.createDirectories(data.resolve("keys"));
        Files.copy(restore.resolve("spaas.db"), newState.resolve("spaas.db"));
        try (Stream<Path> s = Files.walk(restore.resolve("keys"))) {
            for (Path p : s.toList()) {
                Path t = newKeys.resolve(restore.resolve("keys").relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }

        // 4. ključevi su isti, lokalni korisnik se prijavljuje (lozinka i TOTP), ključ klastera čita git
        assertEquals(hex(originalKeys), hex(files(newKeys)));
        SQLiteDataSource restored = new SQLiteDataSource();
        restored.setUrl("jdbc:sqlite:" + newState.resolve("spaas.db"));
        try (Connection c = restored.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
            assertTrue(rs.next());
            assertEquals("ok", rs.getString(1));
        }
        UserStore restoredUsers = new UserStore(restored);
        UserStore.LocalUser ana = restoredUsers.find(USER).orElseThrow();
        assertTrue(PasswordHasher.verify(USER_PASSWORD, ana.passwordHash()));
        assertTrue(ana.totpEnabled());
        Object newTotpKey = totpKey(newKeys);
        assertArrayEquals(TOTP_SECRET,
                (byte[]) newTotpKey.getClass().getMethod("open", byte[].class).invoke(newTotpKey, ana.totpSecret()));
        String identity = new AgeIdentity(newKeys).current();
        assertArrayEquals(pass, crypto.decrypt(Files.readAllBytes(clone.resolve("secrets/restic/_controller.age")),
                identity));
        Files.delete(passFile);
    }

    // ---------------------------------------------------------------- pomoćno

    /** Repo kao nakon {@code spaas init}: cilj rest-server, primatelji (klaster i recovery), admin vjerodajnice. */
    private static String seedRepo(AgeKeys.KeyPair cluster, AgeKeys.KeyPair recovery, JaggedAgeCrypto crypto)
            throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        List<String> rcpt = List.of(cluster.recipient(), recovery.recipient());
        write(dir, "cluster.yml", "name: e2e\nbaseDomain: test.local\nacmeEmail: a@test.local\ntlsMode: internal\n"
                + "edgeNode: gateway\nbackup:\n  url: rest:http://rest:8000/\n");
        write(dir, Recipients.PATH, "# cluster\n" + cluster.recipient() + "\n# recovery: sef\n" + recovery.recipient()
                + "\n");
        write(dir, "nodes/gateway.yml", "name: gateway\naddress: 10.0.0.1\nhostKey: SHA256:x\n");
        Path admin = dir.resolve(RepoPaths.backupAdmin());
        Files.createDirectories(admin.getParent());
        Files.write(admin, crypto.encrypt(new EnvFile(List.of()).with("RESTIC_REST_USERNAME", ADMIN_USER)
                .with("RESTIC_REST_PASSWORD", ADMIN_PASSWORD).serialize(), rcpt));
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("e2e", "e2e@x");
            g.commit().setMessage("init").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        return bare.toUri().toString();
    }

    private static void write(Path dir, String file, String content) throws IOException {
        Path p = dir.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    /**
     * restic „u kontroleru“: omotač pokreće restic 0.18.1 u testnoj mreži s radnim direktorijem kontrolera montiranim
     * na istu putanju (backup čita relativne putanje). Tajne idu samo kroz okolinu ({@code -e IME} bez vrijednosti).
     */
    private static Path resticWrapper() throws IOException {
        Path script = tmp.resolve("restic-wrapper.sh");
        Files.writeString(script, "#!/bin/sh\n"
                + dockerEnv()
                + "exec docker run --rm --pull never --label " + LABEL_KEY + "=" + LABEL_VALUE + " --network "
                + network.getId() + " --user " + uid + " -v \"$PWD:$PWD:ro\" -w \"$PWD\""
                + " -e RESTIC_REPOSITORY -e RESTIC_PASSWORD -e RESTIC_REST_USERNAME -e RESTIC_REST_PASSWORD"
                + " -e GOMEMLIMIT " + RESTIC_IMAGE + " --no-cache \"$@\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static String dockerEnv() {
        String dockerConfig = System.getenv().getOrDefault("DOCKER_CONFIG",
                Path.of(System.getProperty("user.home"), ".docker").toString());
        String dockerHost = System.getenv("DOCKER_HOST");
        return "export DOCKER_CONFIG='" + dockerConfig + "'\n"
                + (dockerHost == null ? "" : "export DOCKER_HOST='" + dockerHost + "'\n");
    }

    /**
     * Shell blok koraka 2 iz {@code docs/guide/manual-operation.md} („Restoring the controller…“) bez {@code git clone}
     * i {@code age -d} (to radi test), s {@code <backup.url>} zamijenjenim adresom cilja.
     */
    static String guideSteps(String backupUrl) throws IOException {
        String doc = Files.readString(Path.of("../docs/guide/manual-operation.md"));
        int section = doc.indexOf("## Restoring the controller after losing the gateway");
        assertTrue(section >= 0, "nema odjeljka u vodiču");
        int start = doc.indexOf("```sh\n", section) + "```sh\n".length();
        int end = doc.indexOf("```", start);
        List<String> lines = new ArrayList<>();
        for (String l : doc.substring(start, end).split("\n")) {
            String line = l.strip();
            if (line.isEmpty() || line.startsWith("git clone") || line.startsWith("age -d")) {
                continue;
            }
            lines.add(line.replace("<backup.url>", backupUrl));
        }
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("restic restore latest --tag controller")), lines.toString());
        assertTrue(lines.contains("set -a; . ./target.env; set +a"), lines.toString());
        return String.join("\n", lines) + "\n";
    }

    /** Skripta vodiča u imageu restica ({@code sh}), u klonu repoa, kao korisnik testa. */
    private static String guideShell(Path clone, String script) throws Exception {
        Path f = clone.resolve("guide.sh");
        Files.writeString(f, "set -e\n" + script);
        return run(List.of("docker", "run", "--rm", "--pull", "never", "--label", LABEL_KEY + "=" + LABEL_VALUE,
                "--network", network.getId(), "--user", uid, "-e", "HOME=/tmp", "-v", clone + ":/work", "-w", "/work",
                "--entrypoint", "sh", RESTIC_IMAGE, "./guide.sh"), Map.of());
    }

    private static String run(List<String> cmd, Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), "isteklo: " + cmd.get(0));
        String text = new String(out, StandardCharsets.UTF_8);
        for (String v : env.values()) {
            assertFalse(String.join(" ", cmd).contains(v), "tajna u argumentima");
        }
        assertEquals(0, p.exitValue(), text);
        return text;
    }

    /** {@code TotpKey(Path)} je paketni konstruktor (kao u kontroleru: {@code <keys>/totp.key}). */
    private static Object totpKey(Path keys) throws Exception {
        Class<?> c = Class.forName("net.slavus.spaas.auth.TotpKey");
        var ctor = c.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        return ctor.newInstance(keys.resolve("totp.key"));
    }

    private static Map<String, byte[]> files(Path dir) throws IOException {
        Map<String, byte[]> out = new java.util.TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                out.put(dir.relativize(p).toString(), Files.readAllBytes(p));
            }
        }
        return out;
    }

    private static Map<String, String> hex(Map<String, byte[]> files) {
        Map<String, String> out = new java.util.TreeMap<>();
        files.forEach((k, v) -> out.put(k, HexFormat.of().formatHex(v)));
        return out;
    }

    private static void deleteTree(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path f : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(f);
            }
        }
    }
}
