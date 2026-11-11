package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.TagScheme.Candidate;
import net.slavus.spaas.upgrade.TagScheme.Kind;
import net.slavus.spaas.upgrade.UpgradeCheckService.ContainerOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class UpgradeCheckServiceTest {

    static final String APP = "name: app\nnode: edge\n";
    static final String APP_COMPOSE = """
            services:
              app:
                image: ghcr.io/owner/app:1.0
              db:
                image: postgres:16-alpine
                volumes:
                  - ./_data/db:/var/lib/postgresql/data
            """;
    static final String CACHE_COMPOSE = """
            services:
              cache:
                image: redis:7.2
              pinned:
                image: nginx@sha256:%s
              moving:
                image: busybox:latest
              broken:
                image: ${IMAGE}
            """.formatted("c".repeat(64));
    static final String LEGACY = """
            name: legacy
            node: edge
            adoption:
              state: unmanaged
              sourceDir: /opt/legacy
              project: legacy
            """;

    @TempDir Path tmp;
    UpgradeTestRepo repo;
    SQLiteDataSource ds;
    TagCache cache;
    RegistryClient client;
    RegistryCredentials creds;
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-10T08:00:00Z"));
    final List<Duration> sleeps = new ArrayList<>();
    UpgradeCheckService svc;

    @BeforeEach
    void setUp() throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of(
                "services/app/app.yml", APP,
                "services/app/compose.yml", APP_COMPOSE,
                "services/cache/app.yml", "name: cache\nnode: edge\n",
                "services/cache/compose.yml", CACHE_COMPOSE,
                "services/legacy/app.yml", LEGACY,
                "services/legacy/compose.yml", "services:\n  web:\n    image: nginx:1.25\n"));
        ds = TestDb.create(tmp.resolve("t.db"));
        cache = new TagCache(ds);
        client = mock(RegistryClient.class);
        creds = new RegistryCredentials(repo.store, new JaggedAgeCrypto(), () -> repo.age.identity(),
                TestAudit.of(ds));
        svc = new UpgradeCheckService(repo.store, client, creds, cache, now::get, d -> {
            sleeps.add(d);
            now.set(now.get().plus(d));
        }, Runnable::run, true);
    }

    private static ImageRef repoOf(String cacheKey) {
        return argThat(r -> r != null && r.cacheKey().equals(cacheKey));
    }

    private void tags(String cacheKey, TagList result) {
        when(client.listTags(repoOf(cacheKey), any(), anyBoolean())).thenReturn(result);
    }

    @Test
    void refreshAllFetchesManagedVersionedImagesOnce() {
        tags("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1", "2.0")));
        tags("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "17-alpine")));
        tags("docker.io/library/redis", new TagList.Ok(List.of("7.2", "7.4")));
        svc.refreshAll();
        verify(client, times(3)).listTags(any(), any(), anyBoolean());
        verify(client, never()).listTags(repoOf("docker.io/library/nginx"), any(), anyBoolean());
        verify(client, never()).listTags(repoOf("docker.io/library/busybox"), any(), anyBoolean());
        assertEquals(List.of("1.0", "1.1", "2.0"), cache.get("ghcr.io/owner/app").orElseThrow().tags());
        // postgres i redis su na istom hostu (registry-1.docker.io): između njih najmanje 1 s
        assertEquals(List.of(Duration.ofSeconds(1)), sleeps);
    }

    @Test
    void rateLimitedKeepsCacheAndHonoursRetryAfter() {
        tags("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1")));
        tags("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "17-alpine")));
        tags("docker.io/library/redis", new TagList.Ok(List.of("7.2")));
        svc.refreshAll();
        Instant firstFetch = cache.get("docker.io/library/postgres").orElseThrow().fetchedAt();

        now.set(now.get().plus(Duration.ofHours(6)));
        tags("docker.io/library/postgres", new TagList.RateLimited(Duration.ofSeconds(120)));
        svc.refreshAll();
        TagCache.Entry e = cache.get("docker.io/library/postgres").orElseThrow();
        assertEquals(List.of("16-alpine", "17-alpine"), e.tags(), "stari tagovi ostaju");
        assertNotNull(e.error());
        assertEquals(firstFetch, e.fetchedAt());
        Instant limitedAt = e.triedAt();
        assertEquals(limitedAt.plusSeconds(120), e.nextTry());
        // GUI i dalje vidi kandidate i grešku
        ContainerOptions db = svc.options("app").containers().get(1);
        assertEquals(List.of(new Candidate("17-alpine", Kind.MAJOR)), db.newer());
        assertNotNull(db.error());

        now.set(limitedAt.plusSeconds(60));
        svc.refreshAll();
        verify(client, times(2)).listTags(repoOf("docker.io/library/postgres"), any(), anyBoolean());

        now.set(limitedAt.plusSeconds(121));
        tags("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "17-alpine", "18-alpine")));
        svc.refreshAll();
        verify(client, times(3)).listTags(repoOf("docker.io/library/postgres"), any(), anyBoolean());
        TagCache.Entry ok = cache.get("docker.io/library/postgres").orElseThrow();
        assertNull(ok.error());
        assertNull(ok.nextTry());
    }

    @Test
    void failureKeepsOldTags() {
        cache.store("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1")), now.get());
        cache.store("ghcr.io/owner/app", new TagList.Failed("prijava nije uspjela"), now.get().plusSeconds(60));
        TagCache.Entry e = cache.get("ghcr.io/owner/app").orElseThrow();
        assertEquals(List.of("1.0", "1.1"), e.tags());
        assertEquals("prijava nije uspjela", e.error());
        assertEquals(now.get(), e.fetchedAt());
        assertEquals(now.get().plusSeconds(60), e.triedAt());
    }

    @Test
    void optionsReadOnlyFromCache() {
        cache.store("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1", "2.0", "latest")), now.get());
        cache.store("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "17-alpine")), now.get());

        var opts = svc.options("app");
        verifyNoInteractions(client);
        assertEquals(new ContainerOptions("app", "ghcr.io/owner/app:1.0", "1.0",
                List.of(new Candidate("1.1", Kind.MINOR), new Candidate("2.0", Kind.MAJOR)), null, now.get(), false),
                opts.containers().get(0));
        assertTrue(opts.containers().get(1).postgres());
        assertEquals(Optional.of(new Candidate("2.0", Kind.MAJOR)), svc.newest("app"));

        var cacheOpts = svc.options("cache").containers();
        assertEquals(List.of("cache", "pinned", "moving", "broken"),
                cacheOpts.stream().map(ContainerOptions::container).toList());
        assertNull(cacheOpts.get(0).checkedAt(), "još nije provjereno");
        assertEquals(List.of(), cacheOpts.get(1).newer());
        assertNotNull(cacheOpts.get(3).error());
        assertEquals(Optional.empty(), svc.newest("cache"));
        verifyNoInteractions(client);

        var hints = svc.hints(ClusterState.load(repo.store));
        assertEquals(new UpgradeCheckService.UpgradeHint("app", "2.0", Kind.MAJOR), hints.get("app"));
        assertNull(hints.get("cache"));
        assertNull(hints.get("legacy"));
    }

    @Test
    void refreshTooSoonRejected() {
        tags("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1")));
        tags("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine")));
        svc.refreshService("app");
        verify(client, times(2)).listTags(any(), any(), anyBoolean());

        now.set(now.get().plus(Duration.ofMinutes(1)));
        RefreshTooSoonException e = assertThrows(RefreshTooSoonException.class, () -> svc.refreshService("app"));
        assertTrue(e.retryAfter().compareTo(Duration.ofMinutes(4)) >= 0, e.retryAfter().toString());
        verify(client, times(2)).listTags(any(), any(), anyBoolean());

        now.set(now.get().plus(Duration.ofMinutes(5)));
        svc.refreshService("app");
        verify(client, times(4)).listTags(any(), any(), anyBoolean());

        assertThrows(ServiceNotFoundException.class, () -> svc.refreshService("nema"));
        ValidationException unmanaged = assertThrows(ValidationException.class, () -> svc.refreshService("legacy"));
        assertEquals("SERVICE_UNMANAGED", unmanaged.violations().getFirst().code());
    }

    /** Host imagea pisan velikim slovima nalazi zapis {@code insecure} iz cluster.yml (mala slova). */
    @Test
    void insecureLookupIsNormalized() throws Exception {
        UpgradeTestRepo other = new UpgradeTestRepo(tmp.resolve("other"), Map.of(
                "cluster.yml", UpgradeTestRepo.CLUSTER + "registries:\n  - host: reg.example.hr\n    insecure: true\n",
                "services/priv/app.yml", "name: priv\nnode: edge\n",
                "services/priv/compose.yml", "services:\n  web:\n    image: Reg.Example.HR/team/web:1.0\n"));
        UpgradeCheckService s = new UpgradeCheckService(other.store, client,
                new RegistryCredentials(other.store, new JaggedAgeCrypto(), () -> other.age.identity(), TestAudit.of(ds)),
                cache, now::get, d -> {}, Runnable::run, true);
        when(client.listTags(any(), any(), anyBoolean())).thenReturn(new TagList.Ok(List.of("1.0")));
        s.refreshAll();
        verify(client).listTags(argThat(r -> r.repository().equals("team/web")), eq(Optional.empty()), eq(true));
    }

    /**
     * Kandidati za popis servisa se pamte po (repozitorij, zadnji dohvat, tag): drugi poziv ne čita tagove ponovno,
     * novi dohvat daje nove kandidate. Greška predmemorije ne ruši popis (bez oznaka).
     */
    @Test
    void hintsMemoizedAndSurviveCacheFailure() {
        TagCache spy = spy(cache);
        UpgradeCheckService s = new UpgradeCheckService(repo.store, client, creds, spy, now::get, d -> {},
                Runnable::run, true);
        spy.store("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1")), now.get());
        ClusterState state = ClusterState.load(repo.store);
        clearInvocations(spy);
        assertEquals("1.1", s.hints(state).get("app").tag());
        assertEquals("1.1", s.hints(state).get("app").tag());
        verify(spy, times(1)).get("ghcr.io/owner/app");

        now.set(now.get().plusSeconds(60));
        spy.store("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1", "1.2")), now.get());
        assertEquals("1.2", s.hints(state).get("app").tag());

        doThrow(new IllegalStateException("Čitanje predmemorije tagova nije uspjelo")).when(spy).stamps();
        assertEquals(Map.of(), s.hints(state));
    }

    /** {@code refreshAll} briše retke repozitorija koje više nijedan usklađen servis ne koristi. */
    @Test
    void refreshAllPurgesUnusedRepos() {
        cache.store("docker.io/library/stari", new TagList.Ok(List.of("1")), now.get());
        when(client.listTags(any(), any(), anyBoolean())).thenReturn(new TagList.Ok(List.of("1")));
        svc.refreshAll();
        assertTrue(cache.get("docker.io/library/stari").isEmpty());
        assertTrue(cache.get("ghcr.io/owner/app").isPresent());
        assertTrue(cache.get("docker.io/library/redis").isPresent());
    }

    @Test
    void shutdownStopsBackgroundExecutor() {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        UpgradeCheckService s = new UpgradeCheckService(repo.store, client, creds, cache, now::get, d -> {}, ex,
                true);
        s.shutdown();
        assertTrue(ex.isShutdown());
    }

    @Test
    void insecureFlagAndCredentialsPassedToClient() {
        creds.put("ghcr.io", new RegistryCredentials.Creds("ana", "tajna"), false, "admin");
        tags("ghcr.io/owner/app", new TagList.Ok(List.of("1.0")));
        tags("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine")));
        svc.refreshService("app");
        verify(client).listTags(repoOf("ghcr.io/owner/app"),
                org.mockito.ArgumentMatchers.eq(Optional.of(new RegistryCredentials.Creds("ana", "tajna"))),
                org.mockito.ArgumentMatchers.eq(false));
        verify(client).listTags(repoOf("docker.io/library/postgres"),
                org.mockito.ArgumentMatchers.eq(Optional.empty()), org.mockito.ArgumentMatchers.eq(false));
    }
}
