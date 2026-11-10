package net.slavus.spaas.templates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import net.slavus.spaas.secrets.EnvEntry;
import org.junit.jupiter.api.Test;

class TemplateRendererTest {

    private static Template template(String yml) {
        return Template.parse("t1", yml.getBytes(StandardCharsets.UTF_8), ("""
                services:
                  web:
                    image: x/y:1.0
                    command: ["--host", "${domain}", "--name", "${name}", "$${KEEP}", "${OTHER}"]
                """).getBytes(StandardCharsets.UTF_8));
    }

    private static String env(TemplateRenderer.Rendered r, String key) {
        return r.env().entries().stream().filter(e -> e.key().equals(key)).map(EnvEntry::value).findFirst()
                .orElseThrow();
    }

    @Test
    void substitutesNameDomainAndSecretsOnly() {
        Template t = template("""
                name: T
                description: d
                expose: {container: web, port: 8080}
                secrets: [PW, TOKEN:hex]
                env:
                  HOST: ${domain}
                  NAME: ${name}
                  PASSWORD: ${secret:PW}
                  AGAIN_SECRET: x-${secret:PW}-y
                  TOKEN: ${secret:TOKEN}
                """);

        TemplateRenderer.Rendered r = TemplateRenderer.render(t, "my-app", "app.example.com");

        assertEquals("app.example.com", env(r, "HOST"));
        assertEquals("my-app", env(r, "NAME"));
        assertEquals(32, env(r, "PASSWORD").length());
        assertEquals("x-" + env(r, "PASSWORD") + "-y", env(r, "AGAIN_SECRET"));
        assertTrue(env(r, "TOKEN").matches("[0-9a-f]{64}"));
        String compose = new String(r.compose(), StandardCharsets.UTF_8);
        assertTrue(compose.contains("app.example.com"));
        assertTrue(compose.contains("my-app"));
        // $${X} (escape za compose) i nepoznate ${X} reference ostaju za docker compose
        assertTrue(compose.contains("$${KEEP}"));
        assertTrue(compose.contains("${OTHER}"));
        assertFalse(compose.contains(env(r, "PASSWORD")));
    }

    @Test
    void appSpecCarriesExposeAndBackupWithoutNode() {
        Template t = template("""
                name: T
                description: d
                expose: {container: web, port: 8080}
                backup: {mode: app-stop, pre: [echo a], post: [echo b]}
                """);

        var spec = TemplateRenderer.render(t, "my-app", "app.example.com").appSpec();

        assertEquals("my-app", spec.name());
        assertNull(spec.node());
        assertEquals("web", spec.expose().container());
        assertEquals(8080, spec.expose().port());
        assertEquals("app-stop", spec.backup().mode());
        assertEquals(java.util.List.of("echo a"), spec.backup().pre());
        assertEquals(java.util.List.of("echo b"), spec.backup().post());
    }

    @Test
    void templateWithoutExposeRendersWithoutDomain() {
        Template t = Template.parse("t1", "name: T\ndescription: d\n".getBytes(StandardCharsets.UTF_8),
                "services:\n  web:\n    image: x/y:1.0\n".getBytes(StandardCharsets.UTF_8));

        var r = TemplateRenderer.render(t, "my-app", null);

        assertNull(r.appSpec().domain());
        assertNull(r.appSpec().expose());
        assertNull(r.appSpec().backup());
    }

    @Test
    void domainIsRequiredWhenPlaceholderOrExposeUsed() {
        Template t = template("name: T\ndescription: d\nexpose: {container: web, port: 80}\n");
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "my-app", null));
        // ${domain} u composeu bez domene
        Template noExpose = template("name: T\ndescription: d\n");
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(noExpose, "my-app", null));
    }

    /** postInstall kao sh skripta: tajne samo kao {@code "$KLJUČ"} iz .env kontejnera, nikad doslovna vrijednost. */
    @Test
    void postInstallScriptReadsSecretsFromContainerEnvironment() {
        Template t = template("""
                name: T
                description: d
                expose: {container: web, port: 8080}
                secrets: [PW]
                env:
                  ADMIN_PW: ${secret:PW}
                postInstall:
                  - container: web
                    user: git
                    command: [tool, --password, '${secret:PW}', --email, 'admin@${domain}', "it's", 'p-${secret:PW}-q', '']
                """);

        var steps = TemplateRenderer.postInstallSteps(t, "my-app", "app.example.com", null);

        assertEquals(1, steps.size());
        assertEquals("web", steps.get(0).container());
        assertEquals("git", steps.get(0).user());
        assertEquals("exec tool --password \"$ADMIN_PW\" --email admin@app.example.com 'it'\\''s' "
                + "p-\"$ADMIN_PW\"-q ''", steps.get(0).script());
    }
}
