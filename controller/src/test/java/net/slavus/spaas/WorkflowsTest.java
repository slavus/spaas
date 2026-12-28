package net.slavus.spaas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Struktura GitHub workflowa (ci.yml, changelog.yml, release.yml), jreleaser.yml i .trivyignore: changelog i Trivy na
 * PR-u, Trivy skeniranje imageova prije objave, JReleaser release iz changelog/v&lt;verzija&gt;/.
 */
class WorkflowsTest {

    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final ObjectMapper YAML = Mappers.yaml();
    static final String TRIVY = "aquasecurity/trivy-action@";

    static JsonNode yaml(String rel) throws IOException {
        return YAML.readTree(ROOT.resolve(rel).toFile());
    }

    static String text(String rel) throws IOException {
        return Files.readString(ROOT.resolve(rel));
    }

    static List<JsonNode> steps(JsonNode job) {
        List<JsonNode> out = new ArrayList<>();
        job.path("steps").forEach(out::add);
        return out;
    }

    static JsonNode step(JsonNode job, String usesPrefix) {
        return steps(job).stream().filter(s -> s.path("uses").asText().startsWith(usesPrefix)).findFirst()
                .orElseThrow(() -> new AssertionError("nema koraka " + usesPrefix));
    }

    static String runs(JsonNode job) {
        return String.join("\n", steps(job).stream().map(s -> s.path("run").asText()).toList());
    }

    /** Svaka akcija pinana commitom s verzijom u komentaru. */
    @Test
    void actionsPinnedBySha() throws IOException {
        try (Stream<Path> files = Files.list(ROOT.resolve(".github/workflows"))) {
            for (Path f : files.toList()) {
                for (String line : Files.readAllLines(f)) {
                    if (line.strip().startsWith("uses:") || line.strip().startsWith("- uses:")) {
                        assertTrue(line.matches("\\s*-?\\s*uses: [\\w.-]+/[\\w./-]+@[0-9a-f]{40} # v\\d+\\.\\d+\\.\\d+$"),
                                f.getFileName() + ": " + line);
                    }
                }
            }
        }
    }

    /** Trivy vrata: CRITICAL i HIGH koji imaju popravak ruše job; izuzeci samo u .trivyignore. */
    static void assertTrivyGate(JsonNode with, String where) {
        assertEquals("CRITICAL,HIGH", with.path("severity").asText(), where);
        assertEquals("true", with.path("ignore-unfixed").asText(), where);
        assertEquals("1", with.path("exit-code").asText(), where);
        assertEquals(".trivyignore", with.path("trivyignores").asText(), where);
        assertTrue(with.path("version").asText().matches("v\\d+\\.\\d+\\.\\d+"), where + ": pinana verzija Trivyja");
    }

    @Test
    void ciScansRepositoryWithTrivy() throws IOException {
        JsonNode ci = yaml(".github/workflows/ci.yml");
        JsonNode job = ci.path("jobs").path("trivy");
        assertFalse(job.isMissingNode(), "ci.yml: job trivy");
        JsonNode with = step(job, TRIVY).path("with");
        assertEquals("fs", with.path("scan-type").asText());
        assertTrue(with.path("scanners").asText().contains("vuln") && with.path("scanners").asText().contains("misconfig"),
                "ranjivosti i konfiguracija (Dockerfile, compose): " + with);
        assertTrivyGate(with, "ci.yml");
        // ovisnosti repoa (npm, Maven) su naše: i njihove ranjivosti ruše PR (podiže ih Dependabot)
        assertTrue(with.path("vuln-type").isMissingNode() || with.path("vuln-type").asText().contains("library"),
                "ci.yml: ranjivosti biblioteka ruše PR: " + with);
        assertEquals("{\"contents\":\"read\"}", ci.path("permissions").toString());
    }

    @Test
    void changelogEntryRequiredOnPullRequests() throws IOException {
        JsonNode wf = yaml(".github/workflows/changelog.yml");
        JsonNode on = wf.path("on").path("pull_request").path("types");
        for (String t : new String[] {"opened", "synchronize", "reopened", "labeled", "unlabeled"}) {
            assertTrue(on.toString().contains("\"" + t + "\""), "pull_request types: " + t);
        }
        JsonNode lint = wf.path("jobs").path("lint");
        assertTrue(runs(lint).contains("logchange:lint"), runs(lint));
        JsonNode entry = wf.path("jobs").path("entry");
        String cond = entry.path("if").asText();
        assertTrue(cond.contains("github.event.pull_request.user.login != 'dependabot[bot]'"), cond);
        assertTrue(cond.contains("!contains(github.event.pull_request.labels.*.name, 'no-changelog')"), cond);
        String run = runs(entry);
        for (String dir : new String[] {"controller/", "images/", "deploy/", "catalog/"}) {
            assertTrue(run.contains(dir), dir + " u provjeri: " + run);
        }
        assertTrue(run.contains("changelog/unreleased/"), run);
        assertEquals("{\"contents\":\"read\"}", wf.path("permissions").toString());
    }

    @Test
    void releaseRequiresChangelogVersionExceptPreReleases() throws IOException {
        String meta = runs(yaml(".github/workflows/release.yml").path("jobs").path("meta"));
        assertTrue(meta.contains("changelog/v$version/version-summary.md"), meta);
        assertTrue(meta.contains("$prerelease"), "predizdanja bez changeloga: " + meta);
    }

    @Test
    void releaseScansEveryImageBeforeMerge() throws IOException {
        JsonNode jobs = yaml(".github/workflows/release.yml").path("jobs");
        JsonNode scan = jobs.path("scan");
        assertFalse(scan.isMissingNode(), "release.yml: job scan");
        assertTrue(scan.path("needs").toString().contains("build"), scan.path("needs").toString());
        assertTrue(jobs.path("merge").path("needs").toString().contains("scan"), "merge tek nakon skena");
        assertEquals("write", scan.path("permissions").path("security-events").asText());
        jobs.properties().forEach(e -> {
            if (!e.getKey().equals("scan")) {
                assertTrue(e.getValue().path("permissions").path("security-events").isMissingNode(),
                        e.getKey() + ": security-events samo za scan");
            }
        });
        // po imageu dva Trivy koraka: izvještaj (OS paketi i biblioteke/binariji u SARIF, ne ruši job) i vrata
        // (samo OS paketi: CRITICAL i HIGH s popravkom ruše izdanje; popravljaju se podizanjem baznog imagea)
        List<String> gates = new ArrayList<>();
        List<String> reports = new ArrayList<>();
        List<JsonNode> trivy = steps(scan).stream().filter(s -> s.path("uses").asText().startsWith(TRIVY)).toList();
        for (int i = 0; i < trivy.size(); i++) {
            JsonNode s = trivy.get(i);
            JsonNode with = s.path("with");
            String name = s.path("name").asText();
            assertEquals("image", with.path("scan-type").asText(), name);
            if (i > 0) {
                assertTrue(s.path("if").asText().contains("always()"), name + ": i kad prethodni sken padne");
            }
            if ("sarif".equals(with.path("format").asText())) {
                assertEquals("true", with.path("limit-severities-for-sarif").asText(), name);
                assertEquals("CRITICAL,HIGH", with.path("severity").asText(), name);
                assertEquals("true", with.path("ignore-unfixed").asText(), name);
                assertEquals(".trivyignore", with.path("trivyignores").asText(), name);
                assertEquals("os,library", with.path("vuln-type").asText(), name + ": izvještaj ima i binarije");
                assertEquals("0", with.path("exit-code").asText(), name + ": izvještaj ne ruši izdanje");
                reports.add(with.path("image-ref").asText());
            } else {
                assertEquals("os", with.path("vuln-type").asText(), name + ": vrata samo za OS pakete");
                assertTrivyGate(with, name);
                gates.add(with.path("image-ref").asText());
            }
        }
        assertEquals(3, gates.size(), gates.toString());
        assertEquals(gates.stream().sorted().toList(), reports.stream().sorted().toList(), "isti imageovi");
        for (String img : new String[] {"spaas-controller@", "spaas-node@", "spaas-caddy@"}) {
            assertTrue(gates.stream().anyMatch(i -> i.contains(img)), img + " u " + gates);
        }
        JsonNode upload = step(scan, "github/codeql-action/upload-sarif@");
        assertTrue(upload.path("if").asText().contains("always()"), "SARIF i kad sken padne");
    }

    @Test
    void releaseUsesJReleaserForTheGitHubRelease() throws IOException {
        String raw = text(".github/workflows/release.yml");
        assertFalse(raw.contains("gh release create"), "gh release create je zamijenjen JReleaserom");
        JsonNode release = yaml(".github/workflows/release.yml").path("jobs").path("release");
        JsonNode jr = step(release, "jreleaser/release-action@");
        assertTrue(jr.path("with").path("version").asText().matches("\\d+\\.\\d+\\.\\d+"), "pinana verzija JReleasera");
        assertEquals("release", jr.path("with").path("arguments").asText().split(" ")[0]);
        JsonNode env = jr.path("env");
        assertEquals("${{ secrets.GITHUB_TOKEN }}", env.path("JRELEASER_GITHUB_TOKEN").asText());
        assertEquals("${{ needs.meta.outputs.version }}", env.path("JRELEASER_PROJECT_VERSION").asText());
        assertEquals("write", release.path("permissions").path("contents").asText());

        // tag postoji (pushan, kao gh release create --verify-tag); JReleaser ga ne stvara
        String run = runs(release);
        assertTrue(run.contains("git ls-remote --exit-code --tags origin \"refs/tags/$GITHUB_REF_NAME\""), run);
        assertTrue(run.contains("changelog/v$VERSION/version-summary.md") && run.contains("dist/release-notes.md"),
                "bilješke izdanja iz logchangea: " + run);

        JsonNode cfg = yaml("jreleaser.yml");
        JsonNode gh = cfg.path("release").path("github");
        assertEquals("true", gh.path("skipTag").asText(), "JReleaser ne stvara tag: " + gh);
        assertEquals("v{{projectVersion}}", gh.path("tagName").asText());
        assertEquals("false", gh.path("overwrite").asText());
        assertEquals("false", gh.path("update").path("enabled").asText());
        assertEquals("dist/release-notes.md", gh.path("changelog").path("external").asText());
        assertEquals("false", gh.path("checksums").path("enabled").asText(gh.path("checksums").asText()),
                "SHA256SUMS umjesto JReleaserovog checksums.txt");
        assertEquals(".*-.*", gh.path("prerelease").path("pattern").asText(), "predizdanje za verzije s '-'");
        JsonNode files = cfg.path("files").path("artifacts");
        assertTrue(files.toString().contains("dist/install.sh") && files.toString().contains("dist/SHA256SUMS"),
                files.toString());
        assertEquals("NEVER", cfg.path("announce").path("active").asText(), "announceri isključeni");
    }

    /** Svaki izuzetak u .trivyignore ima razlog (komentar iznad) i datum isteka koji još nije prošao predaleko. */
    @Test
    void trivyIgnoreEntriesHaveReasonAndExpiry() throws IOException {
        List<String> lines = Files.readAllLines(ROOT.resolve(".trivyignore"));
        Pattern entry = Pattern.compile("^([A-Z]+-[0-9A-Za-z-]+) exp:(\\d{4}-\\d{2}-\\d{2})$");
        int entries = 0;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i).strip();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            Matcher m = entry.matcher(l);
            assertTrue(m.matches(), "format '<ID> exp:YYYY-MM-DD': " + l);
            assertTrue(i > 0 && lines.get(i - 1).strip().startsWith("#"), "razlog u komentaru iznad: " + l);
            LocalDate exp = LocalDate.parse(m.group(2));
            assertTrue(exp.isBefore(LocalDate.now().plusYears(1)), "istek najviše godinu dana unaprijed: " + l);
            entries++;
        }
        assertTrue(entries <= 20, "izuzeci su iznimka: " + entries);
    }
}
