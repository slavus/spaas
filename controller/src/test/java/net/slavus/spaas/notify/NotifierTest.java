package net.slavus.spaas.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.metrics.MonitoringConfig;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Notifier s lažnim kanalom i lažnim satom: deduplikacija, zbirne poruke, podsjetnik, riješeno, granice, greške. */
class NotifierTest {

    static final Instant T0 = Instant.parse("2026-11-12T10:00:00Z");

    @TempDir
    Path tmp;

    DataSource ds;
    NotifyState state;
    Instant now = T0;
    final List<AttentionItem> items = new ArrayList<>();
    MonitoringConfig.Notify notify = MonitoringConfig.Notify.DEFAULTS;
    final FakeChannel channel = new FakeChannel();
    /** Postavljeni kanali (zadano samo {@link #channel}). */
    List<? extends Notifier.Channel> active;

    /** Bilježi poruke; {@code failWith} != null daje neuspjeh s tim razlogom. */
    static final class FakeChannel implements Notifier.Channel {
        final String name;
        final List<Message> sent = new ArrayList<>();
        int attempts;
        String failWith;

        FakeChannel() {
            this(WebhookChannel.NAME);
        }

        FakeChannel(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void send(Message m) throws Notifier.SendFailed {
            attempts++;
            if (failWith != null) throw new Notifier.SendFailed(failWith);
            sent.add(m);
        }
    }

    @BeforeEach
    void setUp() {
        ds = TestDb.create(tmp.resolve("t.db"));
        state = new NotifyState(ds);
    }

    /** Neispravan monitoring.yml (null = ispravan). */
    String configError;

    Notifier notifier() {
        Notifier n = restarted();
        // zadano: kontroler radi dulje od WARMUP (testovi restarta koriste restarted())
        n.startedAt = T0.minus(Notifier.WARMUP);
        return n;
    }

    /** Notifier upravo pokrenutog kontrolera (WARMUP počinje sada). */
    Notifier restarted() {
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        };
        return new Notifier(() -> List.copyOf(items),
                () -> configError == null
                        ? new Notifier.Settings(new MonitoringConfig(null, null, notify), null, "prod", "example.com",
                                "10.100.0.0/24")
                        : new Notifier.Settings(MonitoringConfig.defaults(), configError, "prod", "example.com",
                                "10.100.0.0/24"),
                () -> NotifySecrets.Values.NONE, (s, v) -> new ArrayList<Notifier.Channel>(active == null ? List.of(channel) : active),
                state, clock);
    }

    static AttentionItem item(String kind, String severity, String subject) {
        return new AttentionItem("node:" + kind + ":" + subject, AttentionItem.NODE, kind, severity, subject, subject,
                null, null, kind + " na " + subject, T0);
    }

    /** Procjena u {@code T0 + seconds}. */
    void at(Notifier n, long seconds) {
        now = T0.plusSeconds(seconds);
        n.evaluate();
    }

    /** Prazno prvo stanje (bez zbirne poruke), kao da je obavijest već uključena. */
    Notifier enabled() {
        Notifier n = notifier();
        at(n, 0);
        assertTrue(channel.sent.isEmpty());
        return n;
    }

    @Test
    void newItemSentAfterSecondEvaluation() {
        Notifier n = enabled();
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        assertTrue(channel.sent.isEmpty(), "prva procjena samo bilježi stavku");
        at(n, 120);
        assertEquals(1, channel.sent.size());
        Message m = channel.sent.get(0);
        assertEquals(Message.OPEN, m.event());
        assertEquals(List.of("node:node-unreachable:web1"), m.items().stream().map(AttentionItem::key).toList());
        assertEquals("[spaas prod] 1 stavka treba pažnju", m.subject());
        assertEquals("error web1: node-unreachable na web1\n\nhttps://spaas.example.com/\n",
                m.text("https://spaas.example.com/"));
        at(n, 180);
        assertEquals(1, channel.sent.size(), "već poslana stavka se ne šalje ponovno");
    }

    @Test
    void flappingThresholdNotifiesOnce() {
        Notifier n = enabled();
        AttentionItem disk = item("node-disk", "warn", "web1");
        long t = 0;
        // titra svaku procjenu: nikad nije viđena dvaput zaredom, pa se ne šalje
        for (int i = 0; i < 6; i++) {
            t += 60;
            if (i % 2 == 0) items.add(disk);
            else items.clear();
            at(n, t);
        }
        assertTrue(channel.sent.isEmpty(), channel.sent.toString());
        // ostaje: jedna poruka
        items.add(disk);
        at(n, t += 60);
        at(n, t += 60);
        assertEquals(1, channel.sent.size());
        // nestane na jednu procjenu i vrati se: bez „riješeno“ i bez novog otvaranja
        items.clear();
        at(n, t += 60);
        items.add(disk);
        at(n, t += 60);
        at(n, t += 60);
        at(n, t += 60);
        assertEquals(1, channel.sent.size(), channel.sent.toString());
    }

    @Test
    void manyItemsOneDigest() {
        Notifier n = enabled();
        for (int i = 0; i < 30; i++) {
            items.add(item("node-unreachable", "error", "n" + i));
        }
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        Message m = channel.sent.get(0);
        assertEquals(30, m.items().size());
        assertEquals("[spaas prod] 30 stavki treba pažnju", m.subject());
        assertEquals(30, m.text(null).lines().count());
    }

    @Test
    void reminderAfterRepeatHours() {
        Notifier n = enabled();
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        at(n, 120 + 23 * 3600);
        assertEquals(1, channel.sent.size());
        at(n, 120 + 24 * 3600);
        assertEquals(2, channel.sent.size());
        assertEquals(Message.REMINDER, channel.sent.get(1).event());
        at(n, 120 + 25 * 3600);
        assertEquals(2, channel.sent.size(), "sljedeći podsjetnik tek nakon još 24 h");
        at(n, 120 + 48 * 3600);
        assertEquals(3, channel.sent.size());

        // repeatHours: 0 = bez podsjetnika
        notify = new MonitoringConfig.Notify("error", List.of(), 0, true, null, null, List.of());
        at(n, 120 + 200 * 3600);
        assertEquals(3, channel.sent.size());
    }

    @Test
    void resolvedSentWhenGone() {
        Notifier n = enabled();
        items.add(item("node-unreachable", "error", "web1"));
        items.add(item("node-unreachable", "error", "web2"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        items.remove(0);
        for (long t = 180; t < 180 + Notifier.RESOLVE_AFTER_SECONDS; t += 60) {
            at(n, t);
        }
        assertEquals(1, channel.sent.size(), "nestanak traje barem RESOLVE_AFTER_SECONDS");
        at(n, 180 + Notifier.RESOLVE_AFTER_SECONDS);
        assertEquals(2, channel.sent.size());
        Message m = channel.sent.get(1);
        assertEquals(Message.RESOLVED, m.event());
        assertEquals("[spaas prod] riješeno: 1 stavka", m.subject());
        assertEquals("riješeno web1: node-unreachable na web1\n", m.text(null));
        at(n, 540);
        assertEquals(2, channel.sent.size());

        // resolved: false → nestanak se ne javlja
        notify = new MonitoringConfig.Notify("error", List.of(), 24, false, null, null, List.of());
        items.clear();
        for (long t = 600; t <= 1200; t += 60) {
            at(n, t);
        }
        assertEquals(2, channel.sent.size());
        assertEquals(Map.of(), state.rows());
        assertEquals(java.util.Set.of(NotifyState.SNAPSHOT_MARKER), state.sent(WebhookChannel.NAME).keySet());
    }

    @Test
    void restartDoesNotResend() {
        Notifier n = enabled();
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        // restart: novo stanje u heapu, ista baza
        state = new NotifyState(ds);
        Notifier restarted = notifier();
        at(restarted, 300);
        at(restarted, 360);
        assertEquals(1, channel.sent.size(), channel.sent.toString());
    }

    @Test
    void firstEnableSendsOneSnapshot() {
        items.add(item("node-unreachable", "error", "web1"));
        items.add(item("node-disk", "warn", "web2"));
        items.add(item("node-unreachable", "error", "web3"));
        Notifier n = notifier();
        at(n, 0);
        assertEquals(1, channel.sent.size());
        assertEquals(3, channel.sent.get(0).items().size());
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());

        // nijedan kanal više nije postavljen → stanje se briše; ponovno uključivanje opet šalje stanje
        Notifier off = new Notifier(() -> List.copyOf(items), () -> new Notifier.Settings(new MonitoringConfig(null,
                null, notify), null, "prod", null, null), () -> NotifySecrets.Values.NONE, (s, v) -> List.of(),
                state, Clock.fixed(T0, ZoneOffset.UTC));
        off.evaluate();
        assertTrue(state.rows().isEmpty());
        at(n, 180);
        assertEquals(2, channel.sent.size());
        assertEquals(3, channel.sent.get(1).items().size());
    }

    @Test
    void rateLimit20PerHour() {
        Notifier n = enabled();
        // svaka procjena donosi novu stavku, pa je u svakoj nešto za slanje
        long t = 0;
        for (int i = 0; i < 40; i++) {
            items.add(item("node-unreachable", "error", "n" + i));
            at(n, t += 60);
        }
        long firstHour = channel.sent.stream().filter(m -> m.sentAt().isBefore(T0.plusSeconds(3600))).count();
        assertEquals(Notifier.MAX_PER_HOUR, firstHour);
        int before = channel.sent.size();
        // bez novih stavki: zaostatak ide u jednu poruku čim granica dopusti
        for (int i = 0; i < 60; i++) {
            at(n, t += 60);
        }
        List<Message> later = channel.sent.subList(before, channel.sent.size());
        assertFalse(later.isEmpty());
        assertTrue(later.get(0).items().size() > 1, "zaostatak je jedna zbirna poruka");
        long all = channel.sent.stream().mapToLong(m -> m.items().size()).sum();
        assertEquals(40, all, "svaka stavka je poslana točno jednom");
        // nijedan klizni sat nema više od 20 poruka
        for (Message m : channel.sent) {
            long inHour = channel.sent.stream().filter(x -> !x.sentAt().isBefore(m.sentAt())
                    && x.sentAt().isBefore(m.sentAt().plusSeconds(3600))).count();
            assertTrue(inHour <= Notifier.MAX_PER_HOUR, "u satu od " + m.sentAt() + ": " + inHour);
        }
    }

    @Test
    void receiverDownRetriesThenAttention() {
        Notifier n = enabled();
        channel.failWith = "HTTP 503";
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120); // 1. pokušaj
        assertEquals(1, channel.attempts);
        assertTrue(state.attention().isEmpty());
        at(n, 180); // nakon 1 min
        assertEquals(2, channel.attempts);
        for (long t = 240; t < 480; t += 60) at(n, t);
        assertEquals(2, channel.attempts, "odgoda 5 min");
        at(n, 480); // nakon 5 min
        assertEquals(3, channel.attempts);
        for (long t = 540; t < 1380; t += 60) at(n, t);
        assertEquals(3, channel.attempts, "odgoda 15 min");
        assertTrue(state.attention().isEmpty());
        at(n, 1380); // nakon 15 min: zadnji pokušaj, zatim pažnja
        assertEquals(4, channel.attempts);
        List<Attention> a = state.attention();
        assertEquals(1, a.size());
        assertEquals("notify-failed", a.get(0).kind());
        assertEquals("warn", a.get(0).severity());
        assertEquals("webhook", a.get(0).ref());
        assertTrue(a.get(0).message().contains("HTTP 503"), a.get(0).message());
        assertNull(state.sent(WebhookChannel.NAME).get("node:node-unreachable:web1"),
                "stavka nije označena kao poslana");
        // stanje kanala je u bazi: nakon restarta pažnja ostaje (nema lažnog „riješeno“ za notify-failed)
        assertEquals(1, new NotifyState(ds).attention().size());
        List<NotifyState.LogRow> log = state.log();
        assertEquals(4, log.size());
        assertTrue(log.stream().noneMatch(NotifyState.LogRow::ok));

        // primatelj se oporavi: zaostala stavka stiže, pažnja nestaje
        channel.failWith = null;
        at(n, 1380 + 900);
        assertEquals(1, channel.sent.size());
        assertEquals(Message.OPEN, channel.sent.get(0).event());
        assertTrue(state.attention().isEmpty());
    }

    @Test
    void warnNotSentUnlessKindListed() {
        Notifier n = enabled();
        // zadano: minSeverity error, kinds node-cpu, node-mem, node-disk, cert-expiring, backup-late
        items.add(item("node-disk", "warn", "web1"));
        items.add(item("profile-drift", "warn", "web2"));
        items.add(item("metrics-unavailable", "info", "web3"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        assertEquals(List.of("node:node-disk:web1"), channel.sent.get(0).items().stream().map(AttentionItem::key)
                .toList());

        // minSeverity off: samo popisane vrste
        notify = new MonitoringConfig.Notify("off", List.of("profile-drift"), 24, true, null, null, List.of());
        at(n, 180);
        at(n, 240);
        List<String> keys = channel.sent.stream().flatMap(m -> m.items().stream()).map(AttentionItem::key).toList();
        assertTrue(keys.contains("node:profile-drift:web2"), keys.toString());
        assertFalse(keys.contains("node:metrics-unavailable:web3"), keys.toString());
    }

    @Test
    void perChannelStateBacklogReachesRecoveredChannel() {
        FakeChannel email = new FakeChannel(EmailChannel.NAME);
        active = List.of(email, channel);
        Notifier n = enabled();
        assertTrue(email.sent.isEmpty());
        email.failWith = "SMTP 421";
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size(), "webhook radi");
        assertTrue(email.sent.isEmpty());
        // druga stavka dok e-pošta i dalje ne radi
        items.add(item("node-unreachable", "error", "web2"));
        at(n, 180); // e-pošta: 2. pokušaj (stavka web1)
        at(n, 240);
        assertEquals(2, channel.sent.size());
        // e-pošta se oporavi: dobiva sve što je propustila u jednoj poruci, webhook ništa dvaput
        email.failWith = null;
        at(n, 180 + 300);
        assertEquals(1, email.sent.size());
        assertEquals(List.of("node:node-unreachable:web1", "node:node-unreachable:web2"), email.sent.get(0).items()
                .stream().map(AttentionItem::key).toList());
        assertEquals(2, channel.sent.size());
        // riješeno: svaki kanal dobiva svoje
        items.clear();
        at(n, 540);
        at(n, 540 + Notifier.RESOLVE_AFTER_SECONDS);
        assertEquals(Message.RESOLVED, email.sent.get(1).event());
        assertEquals(Message.RESOLVED, channel.sent.get(2).event());
        assertEquals(2, channel.sent.get(2).items().size());
        assertTrue(state.rows().isEmpty(), "nijedan kanal više ne čeka stavke");
    }

    @Test
    void cappedChannelGetsBacklogNextHour() {
        FakeChannel email = new FakeChannel(EmailChannel.NAME);
        active = List.of(email, channel);
        Notifier n = enabled();
        // e-pošta je već na satnoj granici (20 poslanih), webhook nije
        for (int i = 0; i < Notifier.MAX_PER_HOUR; i++) {
            state.log(T0.getEpochSecond() + 1, EmailChannel.NAME, Message.OPEN, 1, true, null);
        }
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        assertTrue(email.sent.isEmpty());
        at(n, 3600 + 60);
        assertEquals(1, email.sent.size(), "nakon sata e-pošta dobiva zaostatak");
        assertEquals(1, channel.sent.size());
    }

    @Test
    void restartSendsNoFalseResolved() {
        Notifier n = enabled();
        items.add(item("node-unreachable", "error", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        // restart kontrolera: izvori su prazni prvih nekoliko minuta (npr. stanje primjene, certifikati)
        List<AttentionItem> before = List.copyOf(items);
        items.clear();
        now = T0.plusSeconds(600);
        Notifier restarted = restarted();
        // izvor se puni tek nakon 6 min (dulje od RESOLVE_AFTER_SECONDS: bez WARMUP bi to bilo „riješeno“)
        for (long t = 600; t < 960; t += 60) {
            at(restarted, t);
        }
        items.addAll(before);
        for (long t = 960; t <= 1800; t += 60) {
            at(restarted, t);
        }
        assertEquals(1, channel.sent.size(), "bez lažnog „riješeno“ i ponovnog otvaranja: " + channel.sent);

        // stvarno nestala stavka se javlja tek nakon WARMUP + RESOLVE_AFTER_SECONDS
        items.clear();
        now = T0.plusSeconds(2400);
        Notifier again = restarted();
        long t = 2400;
        for (; t < 2400 + Notifier.WARMUP.toSeconds() + Notifier.RESOLVE_AFTER_SECONDS; t += 60) {
            at(again, t);
        }
        assertEquals(1, channel.sent.size());
        at(again, t);
        assertEquals(2, channel.sent.size());
        assertEquals(Message.RESOLVED, channel.sent.get(1).event());
    }

    @Test
    void raisedMinSeverityDropsItemsSilently() {
        notify = new MonitoringConfig.Notify("warn", List.of(), 24, true, null, null, List.of());
        Notifier n = enabled();
        items.add(item("profile-drift", "warn", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        notify = new MonitoringConfig.Notify("error", List.of(), 24, true, null, null, List.of());
        for (long t = 180; t <= 1200; t += 60) {
            at(n, t);
        }
        assertEquals(1, channel.sent.size(), "stavka je i dalje tu: nema „riješeno“ " + channel.sent);
        assertEquals(java.util.Set.of(NotifyState.SNAPSHOT_MARKER), state.sent(WebhookChannel.NAME).keySet());
        assertTrue(state.rows().isEmpty());
    }

    @Test
    void brokenMonitoringYmlUsesLastValidAndSendsMonitoringInvalid() {
        enabled(); // ispravne postavke se pamte
        configError = "monitoring.yml: nepoznat ključ";
        items.add(new AttentionItem("cluster:monitoring-invalid:", AttentionItem.CLUSTER, "monitoring-invalid", "warn",
                null, null, null, null, "monitoring.yml nije ispravan", T0));
        // i nakon restarta (zadnje ispravne postavke su u bazi)
        state = new NotifyState(ds);
        Notifier restarted = notifier();
        at(restarted, 60);
        at(restarted, 120);
        assertEquals(1, channel.sent.size());
        assertEquals("cluster:monitoring-invalid:", channel.sent.get(0).items().get(0).key());
        // bez ikad ispravnih postavki obavijesti miruju
        state = new NotifyState(TestDb.create(tmp.resolve("prazna.db")));
        Notifier fresh = notifier();
        at(fresh, 180);
        at(fresh, 240);
        assertEquals(1, channel.sent.size());
    }

    @Test
    void settingsChangedResetsOnlyChangedChannels() {
        Notifier n = notifier();
        state.channelFailed(EmailChannel.NAME, new NotifyState.ChannelFailure(4, T0.getEpochSecond() + 900, "SMTP 421"));
        state.channelFailed(WebhookChannel.NAME, new NotifyState.ChannelFailure(4, T0.getEpochSecond() + 900,
                "HTTP 500"));
        n.settingsChanged(List.of(WebhookChannel.NAME));
        assertEquals(null, state.channel(WebhookChannel.NAME));
        assertEquals("SMTP 421", state.channel(EmailChannel.NAME).reason());
        assertEquals(List.of(EmailChannel.NAME), state.attention().stream().map(Attention::ref).toList());
    }

    @Test
    void escalationSendsOnce() {
        Notifier n = enabled();
        items.add(item("node-disk", "warn", "web1"));
        at(n, 60);
        at(n, 120);
        assertEquals(1, channel.sent.size());
        items.set(0, item("node-disk", "error", "web1"));
        at(n, 180);
        assertEquals(2, channel.sent.size());
        assertEquals(Message.ESCALATED, channel.sent.get(1).event());
        assertEquals("[spaas prod] 1 stavka treba pažnju", channel.sent.get(1).subject());
        // titranje error/warn ne šalje ponovno, ni lakša težina
        for (long t = 240; t <= 600; t += 60) {
            items.set(0, item("node-disk", t % 120 == 0 ? "warn" : "error", "web1"));
            at(n, t);
        }
        assertEquals(2, channel.sent.size(), channel.sent.toString());
    }

    @Test
    void notifierErrorIsAttention() {
        Notifier n = new Notifier(() -> List.copyOf(items), () -> new Notifier.Settings(new MonitoringConfig(null,
                null, notify), null, "prod", null, null), () -> {
                    throw new NotifySecrets.Unavailable("secrets/notify.age se ne može dešifrirati");
                }, (s, v) -> List.of(channel), state, Clock.fixed(T0, ZoneOffset.UTC));
        n.run();
        List<Attention> a = state.attention();
        assertEquals(1, a.size());
        assertEquals("notify-failed", a.get(0).kind());
        assertEquals(NotifyState.SECRETS, a.get(0).ref());
        assertTrue(a.get(0).message().contains("notify.age"), a.get(0).message());
        // procjena koja radi briše tu pažnju
        notifier().run();
        assertTrue(state.attention().isEmpty());
        Notifier broken = new Notifier(() -> {
            throw new IllegalStateException("baza");
        }, () -> new Notifier.Settings(new MonitoringConfig(null, null, notify), null, "prod", null, null),
                () -> NotifySecrets.Values.NONE, (s, v) -> List.of(channel), state, Clock.fixed(T0, ZoneOffset.UTC));
        broken.run();
        assertEquals(NotifyState.NOTIFIER, state.attention().get(0).ref());
    }

    @Test
    void settingsChangedNotBlockedBySendingEvaluation() throws Exception {
        java.util.concurrent.CountDownLatch inSend = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Notifier.Channel slow = new Notifier.Channel() {
            @Override
            public String name() {
                return WebhookChannel.NAME;
            }

            @Override
            public void send(Message m) {
                inSend.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        items.add(item("node-unreachable", "error", "web1"));
        Notifier n = new Notifier(() -> List.copyOf(items), () -> new Notifier.Settings(new MonitoringConfig(null,
                null, notify), null, "prod", null, null), () -> NotifySecrets.Values.NONE, (s, v) -> List.of(slow),
                state, Clock.fixed(T0, ZoneOffset.UTC));
        Thread t = Thread.ofVirtual().start(n::evaluate);
        assertTrue(inSend.await(5, java.util.concurrent.TimeUnit.SECONDS));
        java.util.concurrent.CompletableFuture<Void> change = java.util.concurrent.CompletableFuture.runAsync(
                () -> n.settingsChanged(List.of(WebhookChannel.NAME)));
        change.get(2, java.util.concurrent.TimeUnit.SECONDS); // ne čeka procjenu koja šalje
        release.countDown();
        t.join(5000);
    }

    @Test
    void testSendThrottledPerChannelAndNotByUnconfigured() {
        Notifier n = notifier();
        assertNull(n.test(EmailChannel.NAME), "e-pošta nije postavljena");
        assertTrue(n.test(WebhookChannel.NAME).ok());
        org.junit.jupiter.api.Assertions.assertThrows(Notifier.TestThrottled.class, () -> n.test(WebhookChannel.NAME));
        now = now.plusSeconds(11);
        assertTrue(n.test(WebhookChannel.NAME).ok());
        // probni redovi imaju vlastitu granicu i ne istiskuju zapis redovnih slanja
        state.log(1, WebhookChannel.NAME, Message.OPEN, 1, true, null);
        for (int i = 0; i < NotifyState.MAX_TEST_LOG + 20; i++) {
            state.log(2 + i, WebhookChannel.NAME, Message.TEST, 0, true, null);
        }
        java.util.List<NotifyState.LogRow> log = state.log();
        assertEquals(NotifyState.LOG_PAGE, log.size());
        assertEquals(NotifyState.MAX_TEST_LOG, state.log().stream().filter(l -> l.event().equals(Message.TEST))
                .count());
        // redovni red je još u bazi (izvan zadnjih 100 za API, ali nije obrisan)
        assertEquals(1, state.sentSince(WebhookChannel.NAME, 0));
    }
}
