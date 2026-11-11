package net.slavus.spaas.rbac;

import static io.restassured.RestAssured.given;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Korisnici, servisi i {@code cluster/rbac.yml} za QuarkusTestove prava. Servisi se stvaraju kao {@code admin} prije
 * zapisa {@code rbac.yml} (do tada svaki lokalni korisnik ima {@code admin}); {@link #removeRbac} vraća repo na stanje
 * bez {@code rbac.yml}, da ostali testovi u istoj aplikaciji rade kao i prije.
 */
public final class RbacFixture {

    public static final String PASSWORD = "lozinka-test-1234";
    public static final String ADMIN_PASSWORD = "test-lozinka-123";
    public static final String BREAKGLASS_PASSWORD = "test-breakglass-123";
    /** {@code rbac-x}: servis viewera, deva i ownera; {@code rbac-y}: ownerov samo za čitanje; {@code rbac-t}: tim office. */
    public static final String X = "rbac-x";
    public static final String Y = "rbac-y";
    public static final String T = "rbac-t";

    public static final List<String> USERS = List.of("viewer", "dev-x", "owner-x", "operator", "deployer-x",
            "creator-web", "teamer", "teamer2", "access-x", "teamer3", "namecreator", "viewer-office");

    public static final String RBAC = """
            roles:
            - id: deployer
              name: Samo primjena
              perms: [svc.view, svc.deploy]
            - id: creator
              name: Kreator
              perms: [svc.view, svc.create]
            - id: granter
              name: Dodjela bez vlasništva
              perms: [svc.view, svc.deploy, svc.access]
            assignments:
            - {user: admin, role: admin, scope: cluster}
            - {user: viewer, role: viewer, scope: "service:rbac-x"}
            - {user: dev-x, role: dev, scope: "service:rbac-x"}
            - {user: owner-x, role: owner, scope: "service:rbac-x"}
            - {user: owner-x, role: viewer, scope: "service:rbac-y"}
            - {user: operator, role: operator, scope: cluster}
            - {user: deployer-x, role: deployer, scope: "service:rbac-x"}
            - {user: creator-web, role: creator, scope: "label:tim=web"}
            - {user: teamer, role: owner, scope: "service:rbac-t"}
            - {user: teamer, role: creator, scope: "label:tim=web"}
            - {user: teamer2, role: owner, scope: "service:rbac-t"}
            - {user: access-x, role: granter, scope: "service:rbac-x"}
            - {user: access-x, role: creator, scope: "service:rbac-x"}
            - {user: teamer3, role: granter, scope: "service:rbac-t"}
            - {user: teamer3, role: owner, scope: "label:tim=web"}
            - {user: teamer3, role: creator, scope: "label:tim=web"}
            - {user: namecreator, role: creator, scope: "service:rbac-novi"}
            - {user: viewer-office, role: viewer, scope: "label:tim=office"}
            """;

    public static final String COMPOSE = """
            services:
              web:
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/web:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
            """;

    private RbacFixture() {}

    /** Korisnici, servisi i rbac.yml; idempotentno. */
    public static void ensure(UserStore users, GitStore git) {
        for (String u : USERS) {
            if (!users.exists(u)) {
                users.create(u, PASSWORD.toCharArray());
            }
        }
        if (git.read(RepoPaths.rbacYml()).isEmpty()) {
            String admin = login("admin", ADMIN_PASSWORD);
            for (String svc : List.of(X, Y, T)) {
                if (git.read(RepoPaths.appYml(svc)).isEmpty()) {
                    createService(admin, svc, T.equals(svc) ? Map.of("tim", "office") : Map.of());
                }
            }
        }
        writeRbac(git, RBAC);
    }

    public static void writeRbac(GitStore git, String yaml) {
        Optional<byte[]> now = git.read(RepoPaths.rbacYml());
        if (now.isPresent() && new String(now.get(), StandardCharsets.UTF_8).equals(yaml)) {
            return;
        }
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.rbacYml(),
                yaml.getBytes(StandardCharsets.UTF_8)), Set.of(), "test: rbac.yml", "test"));
    }

    /**
     * Repo bez {@code rbac.yml} i baza bez zastavice {@code rbac-bootstrapped}: kao instalacija prije prvog
     * {@code rbac.yml} (inače bi nestala datoteka značila neispravan rbac.yml za sve ostale testove u aplikaciji).
     */
    public static void removeRbac(GitStore git) {
        io.quarkus.arc.Arc.container().instance(net.slavus.spaas.auth.AuthFlags.class).get()
                .clear(net.slavus.spaas.auth.AuthFlags.RBAC_BOOTSTRAPPED);
        if (git.read(RepoPaths.rbacYml()).isPresent()) {
            RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(), Set.of(RepoPaths.rbacYml()),
                    "test: bez rbac.yml", "test"));
        }
    }

    public static String login(String user, String password) {
        return given().contentType(ContentType.JSON)
                .body(Map.of("username", user, "password", password))
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    public static String login(String user) {
        return login(user, PASSWORD);
    }

    public static RequestSpecification as(String token) {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    public static String head(String token) {
        return as(token).get("/api/head").then().statusCode(200).extract().path("head");
    }

    /** Spremanje servisa kroz PUT: N8N_HOST obična varijabla, DB_PASS tajna. */
    public static Map<String, Object> saveBody(String svc, Map<String, String> labels, String compose,
            List<Map<String, Object>> env, String expectedHead) {
        Map<String, Object> spec = new java.util.LinkedHashMap<>();
        spec.put("name", svc);
        spec.put("node", "edge");
        if (!labels.isEmpty()) spec.put("labels", labels);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("spec", spec);
        body.put("compose", compose);
        if (env != null) body.put("env", env);
        body.put("message", svc + ": test prava");
        body.put("apply", false);
        body.put("expectedHead", expectedHead);
        return body;
    }

    public static List<Map<String, Object>> defaultEnv() {
        return List.of(Map.of("key", "N8N_HOST", "value", "x.test.local", "secret", false),
                Map.of("key", "DB_PASS", "value", "Tajna-vrijednost-77", "secret", true));
    }

    private static void createService(String admin, String svc, Map<String, String> labels) {
        // PUT na nepostojeći servis se odbija; stvara se istim ChangeService na kontroleru
        net.slavus.spaas.api.TestServices.create(saveBody(svc, labels, COMPOSE, defaultEnv(), head(admin)));
    }
}
