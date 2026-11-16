package net.slavus.spaas.attention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.api.ApplyStatus;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.ldap.LdapSync;
import net.slavus.spaas.metrics.MetricsAttention;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.provision.UserSshKeys;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.ClusterKeyRotation;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.upgrade.UpgradeCheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AttentionFeedTest {

    /** Sat koji test pomiče. */
    static final class TestClock extends Clock {
        Instant now = Instant.parse("2027-01-10T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final Map<String, byte[]> files = new HashMap<>();
    final List<Drift> drifts = new ArrayList<>();
    final Map<String, List<NodeAttention.Issue>> nodeIssues = new LinkedHashMap<>();
    final Map<String, List<Attention>> serviceIssues = new HashMap<>();
    final List<Attention> metricsCluster = new ArrayList<>();
    final TestClock clock = new TestClock();
    AttentionFeed feed;

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"));
        for (String n : List.of("edge", "n1", "n2")) {
            files.put("nodes/" + n + ".yml", utf8("name: " + n + "\naddress: 10.0.0.1\nhostKey: SHA256:x\n"));
        }
        for (String s : List.of("svc-a", "svc-b")) {
            files.put("services/" + s + "/app.yml", RepoYaml.write(new ServiceSpec(s, s.equals("svc-a") ? "n1" : "n2",
                    null, s.equals("svc-a") ? "shop.example.com" : null, null, null, null, null)));
        }
        files.put("routes/stari.yml", utf8("name: stari\ndomain: stari.example.com\nupstream: 203.0.113.5:80\n"));
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        drifts.add(new Drift(Drift.SERVICE, "svc-a", "n1", Instant.EPOCH, "=== compose.yml ===\n-x\n+y\n", null, null));
        drifts.add(new Drift(Drift.NODE, "n1", "n1", Instant.EPOCH, "=== sysctl ===\n-x\n+y\n", null, null));
        nodeIssues.put("n1", List.of(new NodeAttention.Issue("profile-drift", "info", "odstupa od profila"),
                new NodeAttention.Issue("node-disk", "warn", "disk / 80 % (prag 75 %)", "/"),
                new NodeAttention.Issue("node-disk", "error", "disk /srv 95 % (prag 90 %)", "/srv")));
        nodeIssues.put("n2", List.of(new NodeAttention.Issue("node-unreachable", "error", "node ne odgovara")));
        serviceIssues.put("svc-a", List.of(new Attention("backup-late", "warn", "backup kasni 30 h")));

        feed = new AttentionFeed();
        feed.git = git;
        feed.clock = clock;
        feed.cacheSeconds = 15;
        feed.drift = mock(DriftService.class);
        when(feed.drift.list()).thenAnswer(i -> List.copyOf(drifts));
        feed.applyStatus = mock(ApplyStatus.class);
        when(feed.applyStatus.failed("svc-b")).thenReturn(true);
        feed.watcher = mock(RepoWatcher.class);
        when(feed.watcher.pendingServices()).thenReturn(Set.of());
        feed.applyState = mock(ApplyState.class);
        when(feed.applyState.commitOnlyServices()).thenReturn(Set.of());
        feed.services = mock(ServiceAttention.class);
        when(feed.services.issues(anyString(), any())).thenAnswer(i -> serviceIssues.getOrDefault(
                i.<String>getArgument(0), List.of()));
        feed.nodes = mock(NodeAttention.class);
        when(feed.nodes.all()).thenAnswer(i -> new LinkedHashMap<>(nodeIssues));
        feed.breakglass = mock(Breakglass.class);
        when(feed.breakglass.attention()).thenReturn(List.of(new Attention("breakglass-used", "warn",
                "breakglass je korišten")));
        feed.ldapSync = mock(LdapSync.class);
        feed.userSshKeys = mock(UserSshKeys.class);
        feed.keyRotation = mock(ClusterKeyRotation.class);
        feed.upgrades = mock(UpgradeCheckService.class);
        when(feed.upgrades.hints(any())).thenReturn(Map.of("svc-a", new UpgradeCheckService.UpgradeHint("web", "2.0",
                null), "svc-b", new UpgradeCheckService.UpgradeHint("web", "3.0", null)));
        feed.metrics = mock(MetricsAttention.class);
        when(feed.metrics.clusterIssues()).thenAnswer(i -> List.copyOf(metricsCluster));
        // greške kanala obavijesti su u bazi (notify_channel)
        try {
            feed.notifyState = new net.slavus.spaas.notify.NotifyState(net.slavus.spaas.testsupport.TestDb.create(
                    java.nio.file.Files.createTempDirectory("attention-notify").resolve("t.db")));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> keys(List<AttentionItem> items) {
        return items.stream().map(AttentionItem::key).toList();
    }

    /** Korisnik s pravom pregleda servisa {@code services} i pravima klastera {@code cluster}. */
    private static Access access(Set<String> services, Set<Perm> cluster) {
        Access a = mock(Access.class);
        when(a.canView(anyString())).thenAnswer(i -> services.contains(i.<String>getArgument(0)));
        when(a.canCluster(any())).thenAnswer(i -> cluster.contains(i.<Perm>getArgument(0)));
        return a;
    }

    @Test
    void feedHasAllSources() {
        List<AttentionItem> all = feed.all();
        Set<String> sources = new java.util.HashSet<>(all.stream().map(AttentionItem::source).toList());
        assertEquals(Set.of("drift", "apply", "service", "node", "cluster", "upgrade"), sources, all.toString());
        assertTrue(keys(all).containsAll(List.of("drift:drift:svc-a:service", "drift:drift:n1:node", "apply:apply-failed:svc-b",
                "service:backup-late:svc-a", "node:node-disk:n1:/", "node:node-disk:n1:/srv", "node:node-unreachable:n2",
                "cluster:breakglass-used:", "upgrade:upgrade-available:")), keys(all).toString());
        // drift noda već navodi odstupanje od profila
        assertTrue(keys(all).stream().noneMatch(k -> k.startsWith("node:profile-drift")), keys(all).toString());
        AttentionItem up = all.stream().filter(i -> i.source().equals("upgrade")).findFirst().orElseThrow();
        assertEquals("info", up.severity());
        assertEquals("2 servisa imaju noviju verziju", up.message());
        AttentionItem drift = all.stream().filter(i -> i.key().equals("drift:drift:svc-a:service")).findFirst()
                .orElseThrow();
        assertEquals("n1", drift.node());
        assertEquals("service", drift.driftKind());
        // redoslijed: težina, izvor, predmet
        assertEquals(List.of("apply:apply-failed:svc-b", "node:node-disk:n1:/srv", "node:node-unreachable:n2"),
                keys(all).subList(0, 3));
        assertEquals("upgrade:upgrade-available:", keys(all).get(all.size() - 1));
    }

    @Test
    void failingSourceDoesNotBreakFeed() {
        when(feed.nodes.all()).thenThrow(new IllegalStateException("repo nedostupan"));
        List<AttentionItem> all = feed.all();
        assertTrue(keys(all).contains("apply:apply-failed:svc-b"), keys(all).toString());
    }

    @Test
    void keysStableAcrossCalls() {
        List<String> first = keys(feed.all());
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        assertEquals(first, keys(feed.all()));
        // dvije stavke iste vrste na istom servisu: ključ po ref-u, pa uklanjanje prve ne mijenja ključ druge
        serviceIssues.put("svc-a", List.of(new Attention("kept-dir", "warn", "x", "n1:/srv/a/_old/x"),
                new Attention("kept-dir", "warn", "y", "n1:/srv/a/_old/y")));
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        List<AttentionItem> both = feed.all();
        assertTrue(keys(both).containsAll(List.of("service:kept-dir:svc-a:n1:/srv/a/_old/x",
                "service:kept-dir:svc-a:n1:/srv/a/_old/y")), keys(both).toString());
        Instant secondSince = item(both, "service:kept-dir:svc-a:n1:/srv/a/_old/y").since();
        serviceIssues.put("svc-a", List.of(new Attention("kept-dir", "warn", "y", "n1:/srv/a/_old/y")));
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        List<AttentionItem> one = feed.all();
        assertEquals(secondSince, item(one, "service:kept-dir:svc-a:n1:/srv/a/_old/y").since());
        assertEquals("n1:/srv/a/_old/y", item(one, "service:kept-dir:svc-a:n1:/srv/a/_old/y").ref());
        // izvor bez ref-a: redni broj kao zadnja mogućnost
        serviceIssues.put("svc-a", List.of(new Attention("x-kind", "info", "x"), new Attention("x-kind", "info",
                "y")));
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        assertTrue(keys(feed.all()).containsAll(List.of("service:x-kind:svc-a", "service:x-kind:svc-a:2")));
    }

    @Test
    void certExpiringVisibleByDomainOwner() {
        nodeIssues.put("edge", List.of(
                new NodeAttention.Issue("cert-expiring", "warn", "certifikat shop.example.com istječe za 5 dana",
                        "shop.example.com"),
                new NodeAttention.Issue("cert-expiring", "warn", "certifikat stari.example.com istječe za 5 dana",
                        "stari.example.com"),
                new NodeAttention.Issue("cert-expiring", "warn", "certifikat rucno.example.com istječe za 5 dana",
                        "rucno.example.com")));
        String shop = "node:cert-expiring:edge:shop.example.com";
        String route = "node:cert-expiring:edge:stari.example.com";
        String manual = "node:cert-expiring:edge:rucno.example.com";
        // node.view bez servisa: samo vanjska ruta
        List<String> nodeOnly = keys(feed.visible(access(Set.of(), Set.of(Perm.NODE_VIEW))));
        assertTrue(nodeOnly.contains(route), nodeOnly.toString());
        assertFalse(nodeOnly.contains(shop) || nodeOnly.contains(manual), nodeOnly.toString());
        // vidi servis: i njegovu domenu; ručna stranica traži cluster.settings
        List<String> withSvc = keys(feed.visible(access(Set.of("svc-a"), Set.of(Perm.NODE_VIEW))));
        assertTrue(withSvc.containsAll(List.of(shop, route)), withSvc.toString());
        assertFalse(withSvc.contains(manual), withSvc.toString());
        List<String> settings = keys(feed.visible(access(Set.of(), Set.of(Perm.NODE_VIEW, Perm.CLUSTER_SETTINGS))));
        assertTrue(settings.containsAll(List.of(route, manual)), settings.toString());
        // isto pravilo za /api/attention/nodes
        Map<String, List<NodeAttention.Issue>> filtered = feed.visibleNodeIssues(nodeIssues,
                access(Set.of(), Set.of(Perm.NODE_VIEW)));
        assertEquals(List.of("stari.example.com"), filtered.get("edge").stream().map(NodeAttention.Issue::ref)
                .toList());
        assertEquals(nodeIssues.get("n2"), filtered.get("n2"));
    }

    @Test
    void concurrentCallersGetLastListWhileRefreshing() throws Exception {
        List<String> first = keys(feed.all());
        clock.now = clock.now.plus(Duration.ofMinutes(1));
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(feed.nodes.all()).thenAnswer(i -> {
            entered.countDown();
            release.await();
            return Map.of();
        });
        Thread refresher = new Thread(feed::all);
        refresher.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        // dok jedna nit čita izvore (npr. SSH na edge), druga odmah dobije zadnji popis
        assertEquals(first, keys(feed.all()));
        release.countDown();
        refresher.join(5000);
        assertTrue(keys(feed.all()).stream().noneMatch(k -> k.startsWith("node:")));
    }

    @Test
    void sinceKeptWhileItemPresent() {
        Instant start = clock.now;
        feed.all();
        clock.now = start.plus(Duration.ofMinutes(5));
        nodeIssues.put("n2", List.of(new NodeAttention.Issue("node-unreachable", "error", "node ne odgovara"),
                new NodeAttention.Issue("clock-skew", "warn", "sat noda odstupa 90 s")));
        List<AttentionItem> later = feed.all();
        assertEquals(start, item(later, "node:node-unreachable:n2").since());
        assertEquals(start.plus(Duration.ofMinutes(5)), item(later, "node:clock-skew:n2").since());
        // predmemorija 15 s: ista lista bez novog čitanja izvora
        drifts.clear();
        clock.now = clock.now.plusSeconds(10);
        assertTrue(keys(feed.all()).contains("drift:drift:svc-a:service"));
        // stavka koja nestane i vrati se počinje ispočetka
        clock.now = clock.now.plusSeconds(10);
        assertFalse(keys(feed.all()).contains("drift:drift:svc-a:service"));
        drifts.add(new Drift(Drift.SERVICE, "svc-a", "n1", Instant.EPOCH, "=== compose.yml ===\n-x\n+y\n", null, null));
        clock.now = clock.now.plusSeconds(20);
        assertEquals(clock.now, item(feed.all(), "drift:drift:svc-a:service").since());
    }

    private static AttentionItem item(List<AttentionItem> items, String key) {
        return items.stream().filter(i -> i.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError(key + " nije u " + items));
    }

    @Test
    void viewerSeesOnlyOwnServiceItems() {
        List<String> seen = keys(feed.visible(access(Set.of("svc-a"), Set.of())));
        assertEquals(List.of("drift:drift:svc-a:service", "service:backup-late:svc-a"), seen);

        List<String> operator = keys(feed.visible(access(Set.of("svc-a", "svc-b"), Set.of(Perm.NODE_VIEW))));
        assertTrue(operator.containsAll(List.of("drift:drift:n1:node", "node:node-unreachable:n2",
                "upgrade:upgrade-available:", "apply:apply-failed:svc-b")), operator.toString());
        assertTrue(operator.stream().noneMatch(k -> k.startsWith("cluster:")), operator.toString());

        List<String> admin = keys(feed.visible(access(Set.of("svc-a", "svc-b"), Set.of(Perm.NODE_VIEW, Perm.USERS_MANAGE))));
        assertTrue(admin.contains("cluster:breakglass-used:"), admin.toString());
    }

    @Test
    void notifyFailedNeedsClusterSettings() {
        metricsCluster.add(new Attention("monitoring-invalid", "warn", "monitoring.yml nije ispravan"));
        metricsCluster.add(new Attention("metrics-cardinality", "info", "granica serija"));
        // proizvođač notify-failed: kanal koji ni nakon ponavljanja ne radi (Notifier)
        feed.notifyState.channelFailed("webhook", new net.slavus.spaas.notify.NotifyState.ChannelFailure(4, 0,
                "HTTP 500"));
        Access usersManage = access(Set.of(), Set.of(Perm.USERS_MANAGE));
        List<String> um = keys(feed.visible(usersManage));
        assertTrue(um.stream().noneMatch(k -> k.contains("notify-failed") || k.contains("monitoring-invalid")
                || k.contains("metrics-cardinality")), um.toString());
        List<String> settings = keys(feed.visible(access(Set.of(), Set.of(Perm.CLUSTER_SETTINGS))));
        assertTrue(settings.containsAll(List.of("cluster:notify-failed::webhook", "cluster:monitoring-invalid:")),
                settings.toString());
        AttentionItem failed = feed.all().stream().filter(i -> i.kind().equals("notify-failed")).findFirst()
                .orElseThrow();
        assertEquals("warn", failed.severity());
        assertEquals("obavijesti kanalom webhook se ne mogu poslati (HTTP 500)", failed.message());
        assertFalse(settings.contains("cluster:breakglass-used:"), settings.toString());
        List<String> nodeView = keys(feed.visible(access(Set.of(), Set.of(Perm.NODE_VIEW))));
        assertTrue(nodeView.contains("cluster:metrics-cardinality:"), nodeView.toString());
    }

    @Test
    void repoFormatAttentionNeedsClusterSettings() {
        feed.repoFormat = mock(net.slavus.spaas.repo.RepoMigrator.class);
        when(feed.repoFormat.attention()).thenReturn(List.of(new Attention(
                net.slavus.spaas.repo.RepoMigrator.KIND_NEWER, "error", "repo je u formatu 3")));
        AttentionItem newer = feed.all().stream().filter(i -> i.kind().equals("repo-format-newer")).findFirst()
                .orElseThrow();
        assertEquals("cluster", newer.source());
        assertEquals("error", newer.severity());
        assertTrue(keys(feed.visible(access(Set.of(), Set.of(Perm.CLUSTER_SETTINGS)))).contains(newer.key()));
        assertFalse(keys(feed.visible(access(Set.of(), Set.of(Perm.USERS_MANAGE)))).contains(newer.key()));
    }

    @Test
    void controllerBackupAttentionNeedsClusterSettings() {
        feed.controllerBackup = mock(net.slavus.spaas.backup.ControllerBackupService.class);
        when(feed.controllerBackup.attention()).thenReturn(List.of(
                new Attention(net.slavus.spaas.backup.ControllerBackupService.KIND_FAILED, "error", "nije uspio"),
                new Attention(net.slavus.spaas.backup.ControllerBackupService.KIND_STALE, "warn", "48 h"),
                new Attention(net.slavus.spaas.backup.ControllerBackupService.KIND_NO_RECOVERY, "warn", "bez"),
                new Attention(net.slavus.spaas.backup.ControllerBackupService.KIND_UNSUPPORTED, "warn", "sftp"),
                new Attention(net.slavus.spaas.backup.ControllerBackupService.KIND_MAINTENANCE_FAILED, "error", "m",
                        "check")));
        List<AttentionItem> items = feed.all().stream().filter(i -> i.kind().startsWith("controller-backup-"))
                .toList();
        assertEquals(5, items.size(), items.toString());
        for (AttentionItem i : items) {
            assertEquals("cluster", i.source());
            assertTrue(keys(feed.visible(access(Set.of(), Set.of(Perm.CLUSTER_SETTINGS)))).contains(i.key()));
            assertFalse(keys(feed.visible(access(Set.of(), Set.of(Perm.USERS_MANAGE, Perm.NODE_VIEW))))
                    .contains(i.key()));
        }
    }
}
