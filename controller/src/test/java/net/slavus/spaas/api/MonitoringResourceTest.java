package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuditEntry;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.notify.NotifySecrets;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** Postavke nadzora kroz API: tajne u {@code secrets/notify.age}, provjera odredišta, probna poruka, prava. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MonitoringResourceTest {

    static final String TOKEN = "T0K3N-tajni-dio-puta-123";
    static final String PUBLIC_HOOK = "https://93.184.216.34/hooks/" + TOKEN;
    static final String SMTP_PASSWORD = "smtp-lozinka-987";
    static final String SIGNING = "potpisna-tajna-555";

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    Audit audit;

    @Inject
    NotifySecrets secrets;

    @BeforeEach
    void setUp() {
        RbacFixture.ensure(users, git);
    }

    @AfterEach
    void cleanUp() {
        Set<String> deletes = new java.util.HashSet<>();
        for (String p : List.of(RepoPaths.monitoringYml(), RepoPaths.notifySecret())) {
            if (git.read(p).isPresent()) deletes.add(p);
        }
        if (!deletes.isEmpty()) {
            RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(), deletes, "test: bez nadzora", "test"));
        }
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    static Map<String, Object> config(List<String> allowHosts, Map<String, Object> email) {
        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("minSeverity", "error");
        notify.put("kinds", List.of("node-disk"));
        notify.put("repeatHours", 24);
        notify.put("resolved", true);
        notify.put("email", email);
        notify.put("webhook", Map.of("format", "generic"));
        notify.put("allowHosts", allowHosts);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("thresholds", Map.of("cpu", 80, "mem", 75, "disk", 75, "diskCritical", 90, "cpuWindowMinutes", 5));
        c.put("notifications", notify);
        return c;
    }

    static Map<String, Object> smtp(String host, int port) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("host", host);
        e.put("port", port);
        e.put("security", "starttls");
        e.put("user", "spaas");
        e.put("from", "spaas@example.com");
        e.put("to", List.of("ops@example.com"));
        return e;
    }

    static Map<String, Object> body(Map<String, Object> config, String smtpPassword, String webhookUrl,
            String webhookSecret) {
        Map<String, Object> b = new HashMap<>();
        b.put("config", config);
        b.put("smtpPassword", smtpPassword);
        b.put("webhookUrl", webhookUrl);
        b.put("webhookSecret", webhookSecret);
        return b;
    }

    static Response put(String token, Map<String, Object> body) {
        return as(token).body(body).put("/api/monitoring");
    }

    static String admin() {
        return login("admin", RbacFixture.ADMIN_PASSWORD);
    }

    @Test
    void getNeverReturnsSecrets() {
        String admin = admin();
        put(admin, body(config(List.of(), smtp("93.184.216.34", 587)), SMTP_PASSWORD, PUBLIC_HOOK, SIGNING)).then()
                .statusCode(200);
        Response r = as(admin).get("/api/monitoring");
        r.then().statusCode(200);
        String json = r.asString();
        assertFalse(json.contains(TOKEN) || json.contains(SMTP_PASSWORD) || json.contains(SIGNING), json);
        assertEquals(Boolean.TRUE, r.path("secrets.smtpPassword"));
        assertEquals(Boolean.TRUE, r.path("secrets.webhookUrl"));
        assertEquals(Boolean.TRUE, r.path("secrets.webhookSecret"));
        assertEquals("93.184.216.34", r.path("secrets.webhookHost"));
        assertEquals(80, (Integer) r.path("config.thresholds.cpu"));
        assertEquals("93.184.216.34", r.path("config.notifications.email.host"));
        assertEquals(git.head(), r.path("head"));
        // ni u gitu u čistom tekstu
        String yaml = new String(git.read(RepoPaths.monitoringYml()).orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(yaml.contains(SMTP_PASSWORD) || yaml.contains(TOKEN), yaml);
        String age = new String(git.read(RepoPaths.notifySecret()).orElseThrow(), StandardCharsets.ISO_8859_1);
        assertTrue(age.startsWith("age-encryption.org/v1"));
        assertFalse(age.contains(TOKEN) || age.contains(SMTP_PASSWORD) || age.contains(SIGNING));
        // zapis slanja i bez slanja ne otkriva ništa
        assertFalse(as(admin).get("/api/monitoring/log").then().statusCode(200).extract().asString().contains(TOKEN));
    }

    @Test
    void putKeepsSecretOnNull() {
        String admin = admin();
        put(admin, body(config(List.of(), smtp("93.184.216.34", 587)), SMTP_PASSWORD, PUBLIC_HOOK, SIGNING)).then()
                .statusCode(200);
        // null = zadrži; isti SMTP poslužitelj, pa lozinka ostaje
        put(admin, body(config(List.of("intern.lan"), smtp("93.184.216.34", 587)), null, null, null)).then()
                .statusCode(200);
        NotifySecrets.Values v = secrets.read();
        assertEquals(SMTP_PASSWORD, v.smtpPassword());
        assertEquals(PUBLIC_HOOK, v.webhookUrl());
        assertEquals(SIGNING, v.webhookSecret());
        // "" = obriši
        put(admin, body(config(List.of(), smtp("93.184.216.34", 587)), null, null, "")).then().statusCode(200);
        v = secrets.read();
        assertNull(v.webhookSecret());
        assertEquals(PUBLIC_HOOK, v.webhookUrl());
        // drugi SMTP poslužitelj bez nove lozinke: spremljena lozinka ne ide automatski na njega
        Response moved = put(admin, body(config(List.of(), smtp("93.184.216.35", 587)), null, null, null));
        moved.then().statusCode(422);
        assertEquals("NOTIFY_PASSWORD_REQUIRED", moved.path("violations[0].code"));
        // sve obrisano: datoteka nestaje
        put(admin, body(config(List.of(), null), "", "", "")).then().statusCode(200);
        assertTrue(git.read(RepoPaths.notifySecret()).isEmpty());
        assertTrue(secrets.read().empty());
    }

    @Test
    void putIsOneCommitWithAgeFile() {
        String admin = admin();
        String before = git.head();
        Response r = put(admin, body(config(List.of(), null), null, PUBLIC_HOOK, SIGNING));
        r.then().statusCode(200);
        String commit = r.path("commit");
        assertEquals(git.head(), commit);
        assertEquals(before, git.log(2, null).get(1).id(), "točno jedan commit");
        List<String> changed = git.changedPaths(commit);
        assertEquals(Set.of(RepoPaths.monitoringYml(), RepoPaths.notifySecret()), Set.copyOf(changed));
        // ista spremanja bez promjene ne stvaraju commit
        put(admin, body(config(List.of(), null), null, null, null)).then().statusCode(200);
        assertEquals(commit, git.head());
    }

    @Test
    void putRefusesPrivateWebhook() {
        String admin = admin();
        String head = git.head();
        for (String url : List.of("https://10.0.0.5/hook/" + TOKEN, "https://169.254.169.254/latest/" + TOKEN,
                "https://[::1]/x/" + TOKEN, "https://[64:ff9b::a9fe:a9fe]/x/" + TOKEN, "http://93.184.216.34/h/"
                        + TOKEN)) {
            Response r = put(admin, body(config(List.of(), null), null, url, null));
            r.then().statusCode(422);
            assertEquals("NOTIFY_TARGET_NOT_ALLOWED", r.path("violations[0].code"), url);
            assertFalse(r.asString().contains(TOKEN), r.asString());
        }
        Response smtp = put(admin, body(config(List.of(), smtp("192.168.1.10", 587)), SMTP_PASSWORD, null, null));
        smtp.then().statusCode(422);
        assertEquals("NOTIFY_TARGET_NOT_ALLOWED", smtp.path("violations[0].code"));
        Response port = put(admin, body(config(List.of(), smtp("93.184.216.34", 6379)), SMTP_PASSWORD, null, null));
        port.then().statusCode(422);
        Response userinfo = put(admin, body(config(List.of(), null), null, "https://u:p@93.184.216.34/x", null));
        assertEquals("NOTIFY_WEBHOOK_INVALID", userinfo.path("violations[0].code"));
        assertEquals(head, git.head(), "ništa nije spremljeno");
        // interni primatelj iz allowHosts prolazi
        put(admin, body(config(List.of("10.0.0.5"), null), null, "http://10.0.0.5:8080/hook/" + TOKEN, null))
                .then().statusCode(200);
    }

    @Test
    void viewAsCannotPut() {
        String admin = admin();
        as(admin).body(Map.of("username", "operator")).post("/api/auth/view-as").then().statusCode(204);
        try {
            Response r = put(admin, body(config(List.of(), null), null, PUBLIC_HOOK, null));
            r.then().statusCode(403);
            assertEquals("VIEW_AS_READ_ONLY", r.path("code"));
            as(admin).body(Map.of("channel", "webhook")).post("/api/monitoring/test").then().statusCode(403);
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
        assertTrue(git.read(RepoPaths.notifySecret()).isEmpty());
        // bez cluster.settings: ni čitanje
        String operator = login("operator");
        as(operator).get("/api/monitoring").then().statusCode(403);
        as(operator).get("/api/monitoring/log").then().statusCode(403);
        put(operator, body(config(List.of(), null), null, PUBLIC_HOOK, null)).then().statusCode(403);
        as(login("viewer")).body(Map.of("channel", "email")).post("/api/monitoring/test").then().statusCode(403);
    }

    @Test
    void testThrottled() {
        String admin = admin();
        // interni primatelj na kojem nitko ne sluša: slanje brzo ne uspije
        String url = "http://127.0.0.1:1/bot" + TOKEN + "/send";
        put(admin, body(config(List.of("127.0.0.1"), null), null, url, SIGNING)).then().statusCode(200);
        Response first = as(admin).body(Map.of("channel", "webhook")).post("/api/monitoring/test");
        first.then().statusCode(200);
        assertEquals(Boolean.FALSE, first.path("ok"));
        String error = first.path("error");
        assertFalse(error.contains(TOKEN) || error.contains("127.0.0.1") || error.contains(SIGNING), error);
        Response second = as(admin).body(Map.of("channel", "webhook")).post("/api/monitoring/test");
        second.then().statusCode(429);
        assertEquals("NOTIFY_TEST_THROTTLED", second.path("code"));
        assertNotEquals(null, second.header("Retry-After"));
        // probna poruka je u zapisu slanja i u auditu, bez URL-a
        List<Map<String, Object>> log = as(admin).get("/api/monitoring/log").then().statusCode(200).extract()
                .jsonPath().getList("$");
        assertEquals("test", log.get(0).get("event"));
        assertEquals("webhook", log.get(0).get("channel"));
        assertFalse(log.toString().contains(TOKEN));
        List<AuditEntry> tests = audit.query(null, "probna obavijest", null, null, 10).entries();
        assertFalse(tests.isEmpty());
        assertFalse(tests.toString().contains(TOKEN), tests.toString());
        // nepoznat kanal
        as(admin).body(Map.of("channel", "sms")).post("/api/monitoring/test").then().statusCode(422);
    }

    @Test
    void auditHasNoValues() {
        String admin = admin();
        put(admin, body(config(List.of(), smtp("93.184.216.34", 587)), SMTP_PASSWORD, PUBLIC_HOOK, SIGNING)).then()
                .statusCode(200);
        List<AuditEntry> entries = audit.query(null, "postavke nadzora", null, null, 10).entries();
        assertFalse(entries.isEmpty());
        AuditEntry e = entries.get(0);
        assertEquals("admin", e.username());
        String all = e.toString();
        assertFalse(all.contains(TOKEN) || all.contains(SMTP_PASSWORD) || all.contains(SIGNING)
                || all.contains("93.184.216.34/hooks"), all);
        assertTrue(e.detail().contains("nova SMTP lozinka") && e.detail().contains("novi URL webhooka"), e.detail());
        // poruka commita ni u gitu ne nosi vrijednosti
        assertFalse(git.log(1, null).get(0).message().contains(TOKEN));

        // promjena allowHosts i SMTP bez TLS-a se vide u auditu
        Map<String, Object> plain = smtp("relay.lan", 25);
        plain.put("security", "none");
        plain.put("user", null);
        // allowHosts se promijenio, pa se i URL webhooka provjerava ponovno (pravim razrješavanjem IP adrese)
        resource.resolver = h -> h.equals("relay.lan")
                ? new java.net.InetAddress[] {java.net.InetAddress.getByName("10.0.0.25")}
                : net.slavus.spaas.notify.NotifyGuard.DNS.resolve(h);
        try {
            put(admin, body(config(List.of("relay.lan"), plain), "", null, null)).then().statusCode(200);
        } finally {
            resource.resolver = net.slavus.spaas.notify.NotifyGuard.DNS;
        }
        String detail = audit.query(null, "postavke nadzora", null, null, 1).entries().get(0).detail();
        assertTrue(detail.contains("allowHosts: relay.lan"), detail);
        assertTrue(detail.contains("SMTP bez TLS-a (security: none) na relay.lan"), detail);
    }

    @Inject
    MonitoringResource resource;

    @Test
    void onlyChangedChannelsLoseBackoff() {
        net.slavus.spaas.metrics.MonitoringConfig.Notify base = net.slavus.spaas.metrics.MonitoringConfig.Notify
                .DEFAULTS;
        NotifySecrets.Values v = new NotifySecrets.Values("p", "https://a/x", "s");
        // samo pragovi ili težina: nijedan kanal
        assertEquals(Set.of(), MonitoringResource.changedChannels(base, new net.slavus.spaas.metrics.MonitoringConfig
                .Notify("warn", List.of(), 1, false, null, base.webhook(), List.of()), v, v));
        // novi URL webhooka: samo webhook
        assertEquals(Set.of("webhook"), MonitoringResource.changedChannels(base, base, v,
                new NotifySecrets.Values("p", "https://b/x", "s")));
        // nova SMTP lozinka: samo e-pošta; allowHosts: oba
        assertEquals(Set.of("email"), MonitoringResource.changedChannels(base, base, v,
                new NotifySecrets.Values("q", "https://a/x", "s")));
        assertEquals(Set.of("email", "webhook"), MonitoringResource.changedChannels(base,
                new net.slavus.spaas.metrics.MonitoringConfig.Notify("error", base.kinds(), 24, true, null,
                        base.webhook(), List.of("intern.lan")), v, v));
    }

    @Test
    void putWithStaleHeadConflicts() {
        String admin = admin();
        String head = as(admin).get("/api/monitoring").then().statusCode(200).extract().path("head");
        Map<String, Object> first = body(config(List.of(), null), null, null, null);
        first.put("expectedHead", head);
        put(admin, first).then().statusCode(200);
        // drugi prozor s istim (sada starim) HEAD-om ne gazi prvo spremanje
        Map<String, Object> stale = body(config(List.of("intern.lan"), null), null, null, null);
        stale.put("expectedHead", head);
        Response r = put(admin, stale);
        r.then().statusCode(409);
        assertEquals(git.head(), r.path("currentHead"));
        stale.put("expectedHead", git.head());
        put(admin, stale).then().statusCode(200);
    }

    @Test
    void unreadableSecretsRecoveredBySettingAll() {
        String admin = admin();
        // notify.age koji kontroler ne može dešifrirati (npr. šifriran za drugi ključ)
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.notifySecret(),
                "age-encryption.org/v1\n-> X25519 nije-za-nas\n---\n".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "test: nečitljiv notify.age", "test"));
        Response view = as(admin).get("/api/monitoring");
        view.then().statusCode(200);
        assertTrue(view.path("secrets.error") != null);
        Response partial = put(admin, body(config(List.of(), null), null, PUBLIC_HOOK, null));
        partial.then().statusCode(422);
        assertEquals("NOTIFY_SECRETS_UNAVAILABLE", partial.path("violations[0].code"));
        // sve tri tajne iznova: spremanje bez dešifriranja starih
        put(admin, body(config(List.of(), null), "", PUBLIC_HOOK, SIGNING)).then().statusCode(200);
        NotifySecrets.Values v = secrets.read();
        assertEquals(PUBLIC_HOOK, v.webhookUrl());
        assertEquals(SIGNING, v.webhookSecret());
        assertNull(v.smtpPassword());
    }

    @Test
    void putResolvesTargetsOnlyWhenChanged() {
        String admin = admin();
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        resource.resolver = h -> {
            lookups.incrementAndGet();
            return new java.net.InetAddress[] {java.net.InetAddress.getByName("93.184.216.34")};
        };
        try {
            put(admin, body(config(List.of(), smtp("smtp.example.test", 587)), SMTP_PASSWORD,
                    "https://hooks.example.test/x/" + TOKEN, null)).then().statusCode(200);
            assertEquals(2, lookups.get());
            // DNS ne radi: spremanje pragova bez promjene odredišta i dalje prolazi
            resource.resolver = h -> {
                throw new java.net.UnknownHostException(h);
            };
            Map<String, Object> c = config(List.of(), smtp("smtp.example.test", 587));
            put(admin, body(c, null, null, null)).then().statusCode(200);
            // promijenjen SMTP poslužitelj se ponovno provjerava
            Response moved = put(admin, body(config(List.of(), smtp("smtp.example.test", 465)), SMTP_PASSWORD, null,
                    null));
            moved.then().statusCode(422);
            assertEquals("NOTIFY_TARGET_NOT_ALLOWED", moved.path("violations[0].code"));
        } finally {
            resource.resolver = net.slavus.spaas.notify.NotifyGuard.DNS;
        }
    }

    @Test
    void mailClientLogsNothing() throws Exception {
        String admin = admin();
        List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord rec) {
                logged.add(rec.getLoggerName() + " " + rec.getMessage() + (rec.getThrown() == null ? ""
                        : " " + rec.getThrown()));
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        try (net.slavus.spaas.notify.EmailChannelTest.FakeSmtp smtp =
                new net.slavus.spaas.notify.EmailChannelTest.FakeSmtp(true)) {
            Map<String, Object> e = smtp("127.0.0.1", smtp.port());
            e.put("security", "none");
            put(admin, body(config(List.of("127.0.0.1"), e), SMTP_PASSWORD, null, null)).then().statusCode(200);
            root.addHandler(capture);
            Response r = as(admin).body(Map.of("channel", "email")).post("/api/monitoring/test");
            r.then().statusCode(200);
            assertEquals("SMTP 535", r.path("error"));
            assertTrue(smtp.commands.stream().anyMatch(c -> c.toUpperCase().startsWith("AUTH")), smtp.commands
                    .toString());
        } finally {
            root.removeHandler(capture);
        }
        assertTrue(logged.stream().noneMatch(l -> l.startsWith("io.vertx.ext.mail")), logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains(SMTP_PASSWORD) || l.contains("neispravna lozinka")),
                logged.toString());
    }

    @Test
    void inheritedOverrideFieldsFollowGlobal() {
        String admin = admin();
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.monitoringYml(), """
                thresholds: {cpu: 75, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5}
                nodes:
                  n2: {cpu: 90}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Set.of(), "test: nadjačanje", "test"));
        as(admin).get("/api/monitoring").then().statusCode(200)
                .body("overrides.n2.cpu", org.hamcrest.Matchers.equalTo(90))
                .body("overrides.n2.mem", org.hamcrest.Matchers.nullValue())
                .body("config.nodes.n2.mem", org.hamcrest.Matchers.equalTo(75));
        // podignut globalni RAM (80): nadjačanje šalje samo CPU, RAM noda prati globalni
        Map<String, Object> c = config(List.of(), null);
        c.put("thresholds", Map.of("cpu", 75, "mem", 80, "disk", 75, "diskCritical", 90, "cpuWindowMinutes", 5));
        Map<String, Object> b = body(c, null, null, null);
        Map<String, Object> o = new HashMap<>();
        o.put("cpu", 90);
        o.put("mem", null);
        b.put("overrides", Map.of("n2", o));
        put(admin, b).then().statusCode(200);
        String yml = new String(git.read(RepoPaths.monitoringYml()).orElseThrow(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(yml.contains("n2:"), yml);
        assertFalse(yml.replaceAll("(?s).*nodes:", "").contains("mem"), yml);
        as(admin).get("/api/monitoring").then().statusCode(200)
                .body("config.nodes.n2.mem", org.hamcrest.Matchers.equalTo(80))
                .body("config.nodes.n2.cpu", org.hamcrest.Matchers.equalTo(90));
        // ponovno podizanje globalnog slijedi i dalje
        c.put("thresholds", Map.of("cpu", 75, "mem", 85, "disk", 75, "diskCritical", 90, "cpuWindowMinutes", 5));
        put(admin, b).then().statusCode(200);
        as(admin).get("/api/monitoring").then().statusCode(200).body("config.nodes.n2.mem",
                org.hamcrest.Matchers.equalTo(85));
    }
}
