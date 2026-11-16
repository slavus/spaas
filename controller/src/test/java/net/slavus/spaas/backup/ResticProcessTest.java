package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.ExecResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResticProcessTest {

    static final String SECRET = "aws-tajna-0123456789";
    static final String PASSWORD = "restic-lozinka-abcdef";
    static final Map<String, String> REPO = Map.of("RESTIC_REPOSITORY", "s3:https://s3.example/bucket/spaas/alfa");

    @TempDir Path tmp;

    /** Lažni restic: upisuje argv (redak po argumentu), okolinu i prava HOME-a u {@code out/}, pa izvodi {@code body}. */
    private Path fakeRestic(String body) throws Exception {
        Path out = Files.createDirectories(tmp.resolve("out"));
        Path script = tmp.resolve("restic");
        Files.writeString(script, """
                #!/bin/sh
                printf '%%s\\n' "$@" > %1$s/argv
                env > %1$s/env
                cat /proc/self/oom_score_adj > %1$s/oom
                stat -c %%a "$HOME" > %1$s/home-mode
                printf '%%s' "$HOME" > %1$s/home
                %2$s
                """.formatted(out, body));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private ResticProcess process(Path binary) {
        return new ResticProcess(binary, tmp.resolve("state"));
    }

    private String out(String name) throws Exception {
        return Files.readString(tmp.resolve("out").resolve(name), StandardCharsets.UTF_8);
    }

    @Test
    void credentialsOnlyInProcessEnv() throws Exception {
        ResticProcess p = process(fakeRestic("echo izlaz; echo greska >&2; exit 3"));

        ExecResult r = p.run(List.of("--retry-lock", "30m", "check", "--read-data-subset=5%"), Map.of(
                "RESTIC_REPOSITORY", "s3:https://s3.example/bucket/spaas/alfa",
                "RESTIC_PASSWORD", PASSWORD,
                "AWS_ACCESS_KEY_ID", "AKIDEXAMPLE",
                "AWS_SECRET_ACCESS_KEY", SECRET), Duration.ofSeconds(30));

        assertEquals(new ExecResult(3, "izlaz\n", "greska\n"), r);
        assertEquals("--retry-lock\n30m\ncheck\n--read-data-subset=5%\n", out("argv"));
        String env = out("env");
        assertFalse(out("argv").contains(SECRET) || out("argv").contains(PASSWORD));
        assertTrue(env.lines().anyMatch(l -> l.equals("RESTIC_PASSWORD=" + PASSWORD)), env);
        assertTrue(env.lines().anyMatch(l -> l.equals("AWS_SECRET_ACCESS_KEY=" + SECRET)), env);
        assertTrue(env.lines().anyMatch(l -> l.equals("RESTIC_REPOSITORY=s3:https://s3.example/bucket/spaas/alfa")));
        assertTrue(env.lines().anyMatch(l -> l.equals("RESTIC_CACHE_DIR=" + tmp.resolve("state/restic-cache"))),
                env);
        // okolina kontrolera ne curi u podproces (npr. JAVA_HOME, USER, varijable testa)
        for (String l : env.lines().toList()) {
            String key = l.substring(0, Math.max(0, l.indexOf('=')));
            assertTrue(List.of("PATH", "HOME", "RESTIC_CACHE_DIR", "RESTIC_REPOSITORY", "RESTIC_PASSWORD",
                    "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "GOMEMLIMIT", "AWS_EC2_METADATA_DISABLED", "PWD",
                    "SHLVL", "_").contains(key), l);
        }
        // memorija: mekana granica Go GC-a, a OOM killer bira restic, ne kontroler; bez metapodataka EC2
        assertTrue(env.lines().anyMatch(l -> l.equals("GOMEMLIMIT=512MiB")), env);
        assertTrue(env.lines().anyMatch(l -> l.equals("AWS_EC2_METADATA_DISABLED=true")), env);
        assertEquals("1000", out("oom").strip());
        // HOME je privatni privremeni direktorij, obrisan nakon izvođenja
        assertEquals("700", out("home-mode").strip());
        assertFalse(Files.exists(Path.of(out("home"))), out("home"));
        assertEquals("rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(tmp.resolve("state/restic-cache"))));
    }

    @Test
    void runsInGivenWorkingDirectory() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("work"));
        ResticProcess p = process(fakeRestic("pwd > " + tmp.resolve("out/pwd")));

        ExecResult r = p.run(List.of("backup", "spaas.db", "keys"), REPO, Duration.ofSeconds(30), work);

        assertTrue(r.ok(), r.stderr());
        assertEquals(work.toRealPath().toString(), out("pwd").strip());
        assertEquals("backup\nspaas.db\nkeys\n", out("argv"));
    }

    @Test
    void availableOnlyWithExecutableBinary() throws Exception {
        assertTrue(process(fakeRestic("exit 0")).available());
        assertFalse(process(tmp.resolve("nema")).available());
    }

    @Test
    void argsContainingSecretRejected() throws Exception {
        ResticProcess p = process(fakeRestic("exit 0"));

        assertThrows(IllegalArgumentException.class, () -> p.run(List.of("-r", "s3:https://x:" + SECRET + "@h/b"),
                Map.of("AWS_SECRET_ACCESS_KEY", SECRET), Duration.ofSeconds(30)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> p.run(
                List.of("snapshots", "--password=" + PASSWORD), Map.of("RESTIC_PASSWORD", PASSWORD),
                Duration.ofSeconds(30)));
        assertFalse(e.getMessage().contains(PASSWORD), e.getMessage());
        assertFalse(Files.exists(tmp.resolve("out/argv")), "restic se ne smije pokrenuti");
    }

    @Test
    void timeoutKillsProcess() throws Exception {
        ResticProcess p = process(fakeRestic("echo pocetak; exec sleep 60"));

        long start = System.nanoTime();
        ExecResult r = p.run(List.of("prune"), REPO, Duration.ofSeconds(1));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertFalse(r.ok(), r.toString());
        assertTrue(took.compareTo(Duration.ofSeconds(20)) < 0, took.toString());
        assertTrue(r.stdout().contains("pocetak"), r.toString());
        assertTrue(r.stderr().contains("isteka vremena"), r.stderr());
        assertFalse(Files.exists(Path.of(out("home"))), "HOME se briše i nakon prekida");
    }

    @Test
    void outputIsCapped() throws Exception {
        ResticProcess p = process(fakeRestic("head -c 9000000 /dev/zero | tr '\\0' a; echo kraj >&2"));

        ExecResult r = p.run(List.of("snapshots"), REPO, Duration.ofSeconds(30));

        assertTrue(r.ok(), r.stderr());
        assertEquals(ResticProcess.MAX_OUTPUT_BYTES, r.stdout().length());
        assertEquals("kraj\n", r.stderr());
    }

    @Test
    void missingBinaryIsClearError() {
        ResticProcess p = process(tmp.resolve("nema-restica"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> p.run(List.of("check"), Map.of("RESTIC_REPOSITORY", "s3:https://h/b", "RESTIC_PASSWORD",
                        PASSWORD), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("restic"), e.getMessage());
        assertFalse(e.getMessage().contains(PASSWORD), e.getMessage());
    }

    /** {@code rclone:} bi u kontroleru pokretao program, {@code local:} pisao po disku: samo s3: i rest:. */
    @Test
    void onlyS3AndRestRepositories() throws Exception {
        ResticProcess p = process(fakeRestic("exit 0"));

        for (String repo : List.of("rclone:remote:spaas/alfa", "local:/data/keys", "/data/state/x",
                "sftp:u@h:/spaas/alfa", "b2:bucket:spaas")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> p.run(List.of("check"),
                    Map.of("RESTIC_REPOSITORY", repo), Duration.ofSeconds(5)), repo);
            assertFalse(e.getMessage().contains(repo), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> p.run(List.of("check"), Map.of(), Duration.ofSeconds(5)));
        assertFalse(Files.exists(tmp.resolve("out/argv")), "restic se ne smije pokrenuti");
        assertTrue(p.run(List.of("check"), Map.of("RESTIC_REPOSITORY", "rest:https://h:8000/spaas/alfa"),
                Duration.ofSeconds(30)).ok());
    }

    /** Zadana okolina ne mijenja PATH, HOME, cache ni GOMEMLIMIT. */
    @Test
    void envCannotOverrideBase() throws Exception {
        ResticProcess p = process(fakeRestic("exit 0"));

        p.run(List.of("check"), Map.of("RESTIC_REPOSITORY", "s3:https://h/b", "PATH", "/zlo", "HOME", "/data/keys",
                "RESTIC_CACHE_DIR", "/data/keys", "GOMEMLIMIT", "8GiB"), Duration.ofSeconds(30));

        String env = out("env");
        assertTrue(env.lines().anyMatch(l -> l.equals("PATH=" + ResticProcess.PATH)), env);
        assertTrue(env.lines().noneMatch(l -> l.contains("/data/keys") || l.contains("/zlo") || l.contains("8GiB")),
                env);
    }

    /** Privremeni cache {@code restic check} koji je ostavio ubijeni restic briše se; svježi i ostali ostaju. */
    @Test
    void staleCheckCacheRemoved() throws Exception {
        Path cache = Files.createDirectories(tmp.resolve("state/restic-cache"));
        Path stale = Files.createDirectories(cache.resolve("restic-check-cache-111"));
        Files.writeString(stale.resolve("x"), "x");
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(Duration.ofHours(8))));
        Path fresh = Files.createDirectories(cache.resolve("restic-check-cache-222"));
        Path repoCache = Files.createDirectories(cache.resolve("0123abcd"));
        Files.setLastModifiedTime(repoCache, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(Duration.ofDays(30))));

        process(fakeRestic("exit 0")).run(List.of("check"), REPO, Duration.ofSeconds(30));

        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(fresh));
        assertTrue(Files.exists(repoCache), "cache repozitorija čisti restic sam (--cleanup-cache)");
    }
}
