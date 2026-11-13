package net.slavus.spaas.templates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.testsupport.DevTemplates;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Svaki ugrađeni predložak jednom stvarno na lokalnom dockeru: iscrtan sa svježim tajnama, direktoriji
 * {@code _data} kao kod {@link ServiceDeployer#deploy} (vlasnik iz {@code spaas.owner}), {@code docker compose up
 * --wait} (health check) u privremenom projektu jedinstvenog imena, pa {@code down -v}. Ne dira druge projekte
 * (npr. {@code spaas-dev}). Bez dockera ili compose >= 2.23 test se preskače.
 */
class BuiltinTemplatesIT {

    private static final String BASE = "/w";

    @TempDir
    Path tmp;

    private record Out(int code, String text) {}

    @Test
    void garageStartsHealthy() throws Exception {
        Path dir = up("garage", "s3.it.test.local");
        try {
            // Garage odgovara na RPC (tajna iz okoline kontejnera, ne iz naredbenog retka)
            Out status = compose(dir, 60, "exec", "-T", "garage", "/garage", "status");
            assertEquals(0, status.code, status.text);
            // deploy čeka health check: bez njega bi „spreman“ značio samo „pokrenut“
            Out health = docker(30, "inspect", "--format", "{{if .State.Health}}{{.State.Health.Status}}{{end}}",
                    dir.getFileName() + "-garage-1");
            assertEquals("healthy", health.text.strip(), health.text);
        } finally {
            down(dir);
        }
    }

    @Test
    void openldapStartsHealthyAndAdminCanBind() throws Exception {
        Path dir = up("openldap", null);
        try {
            // lozinka se čita iz okoline kontejnera (env_file), nikad nije u argumentima naredbe
            Out bind = compose(dir, 60, "exec", "-T", "ldap", "sh", "-c",
                    "printf %s \"$LDAP_INIT_ROOT_USER_PW\" | ldapwhoami -x -H ldap://localhost:389"
                            + " -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin");
            assertEquals(0, bind.code, bind.text);
            assertTrue(bind.text.contains("dn:uid=admin"), bind.text);
            // anonimni Root DSE je isključen (LDAP_INIT_ALLOW_ANONYMOUS_ROOT_DSE=false), pa health check koji bi se
            // na njega oslanjao ne dokazuje ništa; zato je provjera zdravlja prijava administratora
            Out anon = compose(dir, 60, "exec", "-T", "ldap", "ldapsearch", "-x", "-H", "ldap://localhost:389", "-s",
                    "base", "-b", "", "namingContexts");
            assertTrue(anon.code != 0 || !anon.text.contains("namingContexts:"), anon.text);
            String container = dir.getFileName() + "-ldap-1";
            Out health = docker(30, "inspect", "--format", "{{json .State.Health.Log}}", container);
            assertTrue(health.text.contains("dn:uid=admin"), "health check nije prijava administratora: " + health.text);
            // ni definicija health checka ni izlaz nemaju lozinku
            String pw = Files.readAllLines(dir.resolve(".env")).stream()
                    .filter(l -> l.startsWith("LDAP_INIT_ROOT_USER_PW=")).findFirst().orElseThrow()
                    .substring("LDAP_INIT_ROOT_USER_PW=".length());
            Out def = docker(30, "inspect", "--format", "{{json .Config.Healthcheck}}", container);
            assertTrue(def.code == 0 && !def.text.contains(pw) && !health.text.contains(pw), def.text);
        } finally {
            down(dir);
        }
    }

    /** Iscrtava predložak u {@code tmp/<projekt>} i diže ga; vraća direktorij projekta. */
    private Path up(String id, String domain) throws Exception {
        assumeTrue(docker(30, "info").code == 0, "docker nije dostupan");
        assumeTrue(composeAtLeast(2, 23), "docker compose >= 2.23 nije dostupan");
        assumeTrue(docker(30, "image", "inspect", SpaasImages.node()).code == 0, SpaasImages.node() + " nije izgrađen");

        String project = "spaas-it-" + id + "-" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
        // openldap više nije ugrađen (LDAP je vanjski); ostaje kao predložak za razvoj i testove
        Template t = id.equals(DevTemplates.OPENLDAP) ? DevTemplates.openldap() : TemplateStore.builtin(id);
        TemplateRenderer.Rendered r = TemplateRenderer.render(t, project, t.expose() == null ? null : domain,
                "it.test.local");
        // bez mreže edge (nju na nodeu drži Caddy); sve ostalo kao što ide u git
        byte[] compose = ComposeFile.parse(r.compose()).withoutEdgeNetwork().toYaml();
        Path dir = Files.createDirectory(tmp.resolve(project));
        Files.write(dir.resolve("compose.yml"), compose);
        Files.write(dir.resolve(".env"), r.env().serialize());

        // direktoriji _data istim naredbama kao deploy (mkdir; chown za spaas.owner), kao root na "nodeu"
        ServiceSpec spec = new ServiceSpec(project, "it", null, null, null, null, null, null);
        for (String step : ServiceDeployer.installSteps(BASE, spec, compose)) {
            if (step.startsWith("mkdir -p")) {
                Out o = docker(60, "run", "--rm", "-v", tmp + ":" + BASE, "--entrypoint", "sh", SpaasImages.node(),
                        "-c", step);
                assertEquals(0, o.code, step + ": " + o.text);
            }
        }
        Out o = compose(dir, 300, "up", "-d", "--wait", "--wait-timeout", "240");
        if (o.code != 0) {
            String logs = compose(dir, 60, "logs", "--no-color", "--tail", "80").text;
            down(dir);
            throw new AssertionError(id + ": docker compose up --wait nije uspio:\n" + o.text + "\n" + logs);
        }
        return dir;
    }

    /** {@code down -v} i brisanje {@code _data} (datoteke kontejnera nisu korisnikove, pa kroz docker). */
    private void down(Path dir) throws Exception {
        compose(dir, 120, "down", "-v", "--remove-orphans");
        docker(60, "run", "--rm", "-v", tmp + ":" + BASE, "--entrypoint", "sh", SpaasImages.node(), "-c",
                "rm -rf " + BASE + "/" + dir.getFileName() + "/_data");
    }

    private Out compose(Path dir, int timeoutSec, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("compose", "-p", dir.getFileName().toString(), "-f",
                dir.resolve("compose.yml").toString(), "--project-directory", dir.toString()));
        cmd.addAll(List.of(args));
        return docker(timeoutSec, cmd.toArray(String[]::new));
    }

    private static Out docker(int timeoutSec, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("env", "docker"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("istek vremena: " + String.join(" ", cmd));
        }
        return new Out(p.exitValue(), new String(out, StandardCharsets.UTF_8));
    }

    private static boolean composeAtLeast(int major, int minor) {
        try {
            Out o = docker(30, "compose", "version", "--short");
            if (o.code != 0) return false;
            String[] parts = o.text.trim().replaceFirst("^v", "").split("[.-]");
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a > major || a == major && b >= minor;
        } catch (Exception e) {
            return false;
        }
    }
}
