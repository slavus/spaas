package net.slavus.spaas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code dev/release/prepare.sh <verzija>}: verzija u controller/pom.xml, pom.xml i GUI package(-lock).json,
 * {@code logchange:release}, commit {@code chore(release): <verzija>} i anotirani tag; ne pusha. Test radi u kopiji
 * repoa s lažnim Mavenom ({@code SPAAS_MVN}) koji oponaša logchange release.
 */
class ReleasePrepareTest {

    static final Path SCRIPT = Path.of("..", "dev", "release", "prepare.sh").toAbsolutePath();

    @TempDir
    Path repo;

    record Out(int code, String out) {}

    @BeforeEach
    void setUp() throws Exception {
        write("controller/pom.xml", "<project>\n    <groupId>net.slavus.spaas</groupId>\n    <artifactId>spaas-controller</artifactId>\n"
                + "    <version>0.1.0</version>\n    <dependencies><dependency><version>9.9.9</version></dependency>"
                + "</dependencies>\n</project>\n");
        write("pom.xml", "<project>\n    <artifactId>spaas-changelog</artifactId>\n    <version>0.1.0</version>\n"
                + "    <build><plugins><plugin><version>1.20.0</version></plugin></plugins></build>\n</project>\n");
        write("controller/src/main/webui/package.json", "{\n\t\"name\": \"spaas-webui\",\n\t\"version\": \"0.1.0\",\n"
                + "\t\"dependencies\": {\n\t\t\"x\": \"1.0.0\"\n\t}\n}\n");
        write("controller/src/main/webui/package-lock.json", "{\n\t\"name\": \"spaas-webui\",\n\t\"version\": \"0.1.0\",\n"
                + "\t\"lockfileVersion\": 3,\n\t\"packages\": {\n\t\t\"\": {\n\t\t\t\"name\": \"spaas-webui\",\n"
                + "\t\t\t\"version\": \"0.1.0\"\n\t\t},\n\t\t\"node_modules/x\": {\n\t\t\t\"version\": \"1.0.0\"\n\t\t}\n\t}\n}\n");
        write("changelog/unreleased/001-thing.yml", "title: 'A thing'\ntype: added\n");
        // lažni Maven: logchange:release -DversionToRelease=V premjesti unose u changelog/vV/ i zapiše CHANGELOG.md
        write("fake-mvn", """
                #!/bin/sh
                echo "$@" >> "$PWD/mvn-args"
                v=""
                for a in "$@"; do case "$a" in -DversionToRelease=*) v="${a#-DversionToRelease=}" ;; esac; done
                [ -n "$v" ] || exit 3
                mkdir -p "changelog/v$v"
                mv changelog/unreleased/*.yml "changelog/v$v/"
                echo 2026-12-26 > "changelog/v$v/release-date.txt"
                echo "## $v" > "changelog/v$v/version-summary.md"
                echo "# Changelog $v" > CHANGELOG.md
                """);
        repo.resolve("fake-mvn").toFile().setExecutable(true);
        Files.createDirectories(repo.resolve("dev/release"));
        Files.copy(SCRIPT, repo.resolve("dev/release/prepare.sh"));
        write(".gitignore", "mvn-args\nfake-mvn\n");
        git("init", "-q", "-b", "main");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
    }

    private void write(String rel, String content) throws Exception {
        Path p = repo.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    private String read(String rel) throws Exception {
        return Files.readString(repo.resolve(rel));
    }

    private Out run(List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true);
        pb.environment().put("SPAAS_MVN", repo.resolve("fake-mvn").toString());
        pb.environment().put("GIT_AUTHOR_NAME", "t");
        pb.environment().put("GIT_AUTHOR_EMAIL", "t@example.com");
        pb.environment().put("GIT_COMMITTER_NAME", "t");
        pb.environment().put("GIT_COMMITTER_EMAIL", "t@example.com");
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Out(p.waitFor(), out);
    }

    private Out git(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "tag.gpgSign=false", "-c", "commit.gpgSign=false"));
        cmd.addAll(List.of(args));
        Out o = run(cmd);
        assertEquals(0, o.code(), String.join(" ", args) + ": " + o.out());
        return o;
    }

    private Out prepare(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("sh", "dev/release/prepare.sh"));
        cmd.addAll(List.of(args));
        return run(cmd);
    }

    @Test
    void setsVersionsReleasesChangelogCommitsAndTags() throws Exception {
        Out o = prepare("0.2.0");
        assertEquals(0, o.code(), o.out());
        assertTrue(read("controller/pom.xml").contains("<version>0.2.0</version>"));
        assertTrue(read("controller/pom.xml").contains("<version>9.9.9</version>"), "ovisnosti ostaju");
        assertTrue(read("pom.xml").contains("<version>0.2.0</version>"));
        assertTrue(read("pom.xml").contains("<version>1.20.0</version>"), "verzija plugina ostaje");
        assertTrue(read("controller/src/main/webui/package.json").contains("\t\"version\": \"0.2.0\",\n"));
        String lock = read("controller/src/main/webui/package-lock.json");
        assertEquals(2, lock.split("\"version\": \"0.2.0\"", -1).length - 1, lock);
        assertTrue(lock.contains("\"version\": \"1.0.0\""), lock);
        assertTrue(read("mvn-args").contains("logchange:release"), read("mvn-args"));
        assertTrue(read("mvn-args").contains("-DversionToRelease=0.2.0"), read("mvn-args"));
        assertTrue(Files.exists(repo.resolve("changelog/v0.2.0/001-thing.yml")));

        assertEquals("chore(release): 0.2.0", git("log", "-1", "--format=%s").out().strip());
        assertEquals("tag", git("cat-file", "-t", "v0.2.0").out().strip(), "anotirani tag");
        assertEquals(git("rev-parse", "HEAD").out().strip(), git("rev-parse", "v0.2.0^{commit}").out().strip());
        assertEquals("", git("status", "--porcelain").out().strip(), "sve je commitano");
        assertTrue(o.out().contains("git push"), "ispiše kako pushati: " + o.out());
        assertEquals("", git("remote").out().strip());
    }

    @Test
    void preReleaseKeepsUnreleasedEntriesAndBaseVersion() throws Exception {
        Out o = prepare("0.2.0-rc.1");
        assertEquals(0, o.code(), o.out());
        // release.yml: verzija u pom.xml bez oznake predizdanja
        assertTrue(read("controller/pom.xml").contains("<version>0.2.0</version>"));
        assertTrue(Files.exists(repo.resolve("changelog/unreleased/001-thing.yml")));
        assertFalse(Files.exists(repo.resolve("mvn-args")), "logchange release se ne zove");
        assertEquals("tag", git("cat-file", "-t", "v0.2.0-rc.1").out().strip());
    }

    @Test
    void refusesDirtyTree() throws Exception {
        write("controller/pom.xml", read("controller/pom.xml") + "<!-- x -->\n");
        Out o = prepare("0.2.0");
        assertEquals(1, o.code(), o.out());
        assertTrue(o.out().contains("uncommitted"), o.out());
        assertEquals("1", git("rev-list", "--count", "HEAD").out().strip());
        assertEquals("", git("tag").out().strip());
    }

    @Test
    void refusesExistingTag() throws Exception {
        git("tag", "-a", "v0.2.0", "-m", "x");
        Out o = prepare("0.2.0");
        assertEquals(1, o.code(), o.out());
        assertTrue(o.out().contains("already exists"), o.out());
        assertTrue(read("controller/pom.xml").contains("<version>0.1.0</version>"), "ništa nije promijenjeno");
    }

    @Test
    void refusesInvalidVersionAndEmptyChangelog() throws Exception {
        for (String v : new String[] {"v0.2.0", "0.2", "0.2.0-", "latest"}) {
            Out o = prepare(v);
            assertEquals(1, o.code(), v + ": " + o.out());
        }
        assertEquals(1, prepare().code());
        git("rm", "-q", "changelog/unreleased/001-thing.yml");
        git("commit", "-q", "-m", "prazno");
        Out o = prepare("0.2.0");
        assertEquals(1, o.code(), o.out());
        assertTrue(o.out().contains("changelog/unreleased"), o.out());
        assertEquals("", git("tag").out().strip());
    }
}
