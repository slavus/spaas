package net.slavus.spaas.logs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;
import jakarta.ws.rs.WebApplicationException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.node.NodeExecutor.LineStream;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LogStreamsTest {

    static final Principal ALICE = new Principal("alice", Principal.LOCAL, null, null);

    final Map<String, byte[]> files = new HashMap<>();
    final List<PipeStream> pipes = new java.util.concurrent.CopyOnWriteArrayList<>();
    RecordingExecutor node;
    StreamAuth auth;
    Audit audit;
    AtomicBoolean nodeDown = new AtomicBoolean();
    LogStreams.Settings settings = new LogStreams.Settings(Duration.ofMillis(50), Duration.ofSeconds(30),
            Duration.ofSeconds(15), 10, 3);

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"));
        files.put("nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"));
        files.put("services/web/app.yml",
                RepoYaml.write(new ServiceSpec("web", "edge", null, null, null, null, null, null)));
        files.put("services/web/compose.yml", utf8("""
                services:
                  app:
                    image: nginx:1
                  db:
                    image: postgres:16
                """));
        node = new RecordingExecutor();
        auth = mock(StreamAuth.class);
        when(auth.allowed(any(), any(), any(), any())).thenReturn(true);
        audit = mock(Audit.class);
    }

    @AfterEach
    void tearDown() {
        pipes.forEach(PipeStream::close);
    }

    LogStreams streams() {
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        return new LogStreams(git, n -> {
            if (nodeDown.get()) {
                throw new IllegalStateException("SSH povezivanje na edge nije uspjelo");
            }
            return node;
        }, auth, audit, settings);
    }

    static LogStreams.Request req(Principal p, String container, int tail) {
        return new LogStreams.Request("tok", p, "web", container, tail, null, "10.0.0.1");
    }

    /** Tok koji čeka dok test ne upiše retke; bilježi zatvaranje. */
    static final class PipeStream implements LineStream {
        final PipedWriter w = new PipedWriter();
        final BufferedReader r;
        final AtomicBoolean closed = new AtomicBoolean();

        PipeStream() {
            try {
                r = new BufferedReader(new PipedReader(w, 1 << 16));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        void write(String s) {
            try {
                w.write(s);
                w.flush();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public BufferedReader reader() {
            return r;
        }

        @Override
        public void close() {
            closed.set(true);
            try {
                w.close();
            } catch (IOException e) {
                // ništa
            }
        }
    }

    PipeStream pipe() {
        PipeStream p = new PipeStream();
        pipes.add(p);
        return p;
    }

    static void await(BooleanSupplier cond, String what) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("nije se dogodilo: " + what);
            }
            Thread.sleep(10);
        }
    }

    static List<LogEvent> completed(AssertSubscriber<LogEvent> s) {
        s.awaitCompletion(Duration.ofSeconds(5));
        return s.getItems();
    }

    static LogEvent last(List<LogEvent> items) {
        return items.get(items.size() - 1);
    }

    @Test
    void linesParsedWithContainerAndTs() throws Exception {
        node.onStream(c -> RecordingExecutor.textStream(
                "web-app-1  | 2026-11-12T10:00:00.123456789Z pokrenut na :80\n"
                        + "web-db-1   | 2026-11-12T10:00:01.5Z ready\n"
                        + "bez prefiksa\n"));
        List<LogEvent> items = completed(streams().open(req(ALICE, null, 100))
                .subscribe().withSubscriber(AssertSubscriber.create(100)));
        assertEquals(List.of(LogEvent.line("web-app-1", "2026-11-12T10:00:00.123456789Z", "pokrenut na :80"),
                LogEvent.line("web-db-1", "2026-11-12T10:00:01.5Z", "ready"),
                LogEvent.line("", "", "bez prefiksa"), LogEvent.end(LogEvent.EXITED)), items);
        // timeout na nodeu: najdulje trajanje toka (u testu 30 s) + 30 s
        assertEquals(List.of("exec timeout -k 10 60 docker compose -f /services/web/compose.yml --project-name web"
                + " logs -f --no-color --timestamps --tail 100"), node.commands());
        verify(audit).record("alice", LogStreams.AUDIT_ACTION, "web", "svi kontejneri", "10.0.0.1");
        await(() -> node.closes() == 1, "zatvaranje izvršitelja");
    }

    @Test
    void containerFilterIsComposeServiceAndQuoted() {
        node.onStream(c -> RecordingExecutor.textStream(""));
        completed(streams().open(req(ALICE, "db", 0)).subscribe().withSubscriber(AssertSubscriber.create(10)));
        assertTrue(node.commands().get(0).endsWith(" logs -f --no-color --timestamps --tail 0 db"),
                node.commands().toString());
        verify(audit).record("alice", LogStreams.AUDIT_ACTION, "web", "kontejner db", "10.0.0.1");
    }

    @Test
    void unknownContainer404() {
        node.onStream(c -> RecordingExecutor.textStream(""));
        LogStreams s = streams();
        for (String bad : List.of("nema", "db; rm -rf /", "$(id)", "../db", "db\nx")) {
            WebApplicationException e = assertThrows(WebApplicationException.class, () -> s.open(req(ALICE, bad, 10)));
            assertEquals(404, e.getResponse().getStatus(), bad);
        }
        assertThrows(ServiceNotFoundException.class,
                () -> s.open(new LogStreams.Request("tok", ALICE, "nema", null, 10, null, null)));
        for (int tail : new int[] {-1, 1001}) {
            assertEquals(400, assertThrows(WebApplicationException.class, () -> s.open(req(ALICE, null, tail)))
                    .getResponse().getStatus());
        }
        assertEquals(List.of(), node.commands());
        assertEquals(0, s.openCount());
    }

    @Test
    void textFilterAppliedOnController() {
        node.onStream(c -> RecordingExecutor.textStream(
                "web-app-1 | 2026-11-12T10:00:00Z GET / 200\nweb-app-1 | 2026-11-12T10:00:01Z ERROR pukao\n"
                        + "web-db-1 | 2026-11-12T10:00:02Z error: veza\n"));
        List<LogEvent> items = completed(streams().open(new LogStreams.Request("tok", ALICE, "web", null, 10,
                "Error", null)).subscribe().withSubscriber(AssertSubscriber.create(10)));
        assertEquals(List.of("ERROR pukao", "error: veza"),
                items.stream().filter(e -> e.type().equals("line")).map(LogEvent::text).toList());
        // tekst filtera nikad ne ide u naredbu
        assertFalse(node.commands().get(0).toLowerCase().contains("error"));
    }

    @Test
    void rateLimitEmitsGap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            sb.append("web-app-1 | 2026-11-12T10:00:00Z redak ").append(i).append('\n');
        }
        node.onStream(c -> RecordingExecutor.textStream(sb.toString()));
        List<LogEvent> items = completed(streams().open(req(ALICE, null, 1000))
                .subscribe().withSubscriber(AssertSubscriber.create(Long.MAX_VALUE)));
        long lines = items.stream().filter(e -> e.type().equals("line")).count();
        assertEquals(LogStreams.RATE, lines);
        assertEquals(LogEvent.gap(1000 - LogStreams.RATE), items.get(items.size() - 2));
        assertEquals(LogEvent.end(LogEvent.EXITED), last(items));
    }

    /** Preglednik ne prima: reci čekaju samo u ograničenoj redici, ostatak se broji (bez rasta memorije). */
    @Test
    void slowClientDropsWithCounter() throws Exception {
        String big = "x".repeat(8000);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("web-app-1 | 2026-11-12T10:00:00Z ").append(big).append('\n');
        }
        node.onStream(c -> RecordingExecutor.textStream(sb.toString()));
        LogStreams s = streams();
        AssertSubscriber<LogEvent> sub = s.open(req(ALICE, null, 100)).subscribe()
                .withSubscriber(AssertSubscriber.create(0));
        await(() -> node.closes() == 1, "kraj čitanja");
        sub.request(Long.MAX_VALUE);
        List<LogEvent> items = completed(sub);
        long lines = items.stream().filter(e -> e.type().equals("line")).count();
        long dropped = items.stream().filter(e -> e.type().equals("gap")).mapToLong(LogEvent::dropped).sum();
        assertTrue(lines * (8000 + 64) <= LogStreams.MAX_QUEUE_CHARS, "u redici: " + lines);
        assertTrue(lines > 0);
        assertEquals(100, lines + dropped);
        assertEquals(LogEvent.end(LogEvent.EXITED), last(items));
    }

    @Test
    void longLineTruncated() {
        node.onStream(c -> RecordingExecutor.textStream("a".repeat(100_000) + "\nkratak\n"));
        List<LogEvent> items = completed(streams().open(req(ALICE, null, 10))
                .subscribe().withSubscriber(AssertSubscriber.create(10)));
        String text = items.get(0).text();
        assertEquals(LogStreams.MAX_LINE + 1, text.length());
        assertTrue(text.endsWith("…"));
        assertEquals("kratak", items.get(1).text());
    }

    @Test
    void streamEndsOnRoleRevoked() throws Exception {
        AtomicBoolean allowed = new AtomicBoolean(true);
        when(auth.allowed(any(), any(), any(), any())).thenAnswer(i -> allowed.get());
        PipeStream p = pipe();
        node.onStream(c -> p);
        LogStreams s = streams();
        AssertSubscriber<LogEvent> sub = s.open(req(ALICE, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(100));
        p.write("web-app-1 | 2026-11-12T10:00:00Z prije\n");
        await(() -> sub.getItems().size() == 1, "prvi redak");
        allowed.set(false);
        List<LogEvent> items = completed(sub);
        assertEquals(LogEvent.end(LogEvent.FORBIDDEN), last(items));
        assertEquals(2, items.size());
        await(() -> p.closed.get() && node.closes() == 1, "zatvaranje toka i izvršitelja");
        assertEquals(0, s.openCount());
        verify(auth, org.mockito.Mockito.atLeastOnce()).allowed("tok", "web", Perm.SVC_LOGS, null);
    }

    @Test
    void streamEndsOnLogout() throws Exception {
        // odjava briše sesiju: StreamAuth za taj token više ne daje pravo (vidi StreamAuthTest)
        java.util.Set<String> sessions = java.util.concurrent.ConcurrentHashMap.newKeySet();
        sessions.add("tok");
        when(auth.allowed(any(), any(), any(), any())).thenAnswer(i -> sessions.contains(i.<String>getArgument(0)));
        PipeStream p = pipe();
        node.onStream(c -> p);
        LogStreams s = streams();
        AssertSubscriber<LogEvent> sub = s.open(req(ALICE, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(100));
        Thread.sleep(150);
        assertFalse(sub.hasCompleted());
        sessions.remove("tok");
        assertEquals(List.of(LogEvent.end(LogEvent.FORBIDDEN)), completed(sub));
        await(() -> p.closed.get() && node.closes() == 1, "zatvaranje");
    }

    @Test
    void streamEndsWhenViewAsEnds() throws Exception {
        AtomicReference<String> viewAs = new AtomicReference<>("viewer");
        when(auth.allowed(any(), any(), any(), any()))
                .thenAnswer(i -> java.util.Objects.equals(viewAs.get(), i.getArgument(3)));
        PipeStream p = pipe();
        node.onStream(c -> p);
        LogStreams s = streams();
        Principal admin = new Principal("admin", Principal.LOCAL, null, "viewer");
        AssertSubscriber<LogEvent> sub = s.open(req(admin, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(100));
        Thread.sleep(150);
        assertFalse(sub.hasCompleted());
        viewAs.set(null);
        assertEquals(List.of(LogEvent.end(LogEvent.FORBIDDEN)), completed(sub));
        verify(audit).record("admin", LogStreams.AUDIT_ACTION, "web", "svi kontejneri, kao viewer", "10.0.0.1");
        await(() -> p.closed.get(), "zatvaranje");
    }

    @Test
    void perUserLimit429() throws Exception {
        node.onStream(c -> pipe());
        LogStreams s = streams();
        List<AssertSubscriber<LogEvent>> subs = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            subs.add(s.open(req(ALICE, null, 10)).subscribe().withSubscriber(AssertSubscriber.create(10)));
        }
        await(() -> node.commands().size() == 3, "tri toka");
        WebApplicationException e = assertThrows(WebApplicationException.class, () -> s.open(req(ALICE, null, 10)));
        assertEquals(429, e.getResponse().getStatus());
        assertEquals(LogStreams.LIMIT_CODE, ((Map<?, ?>) e.getResponse().getEntity()).get("code"));
        // drugi korisnik može
        s.open(req(new Principal("bob", Principal.LOCAL, null, null), null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(10));
        // zatvoren tok oslobađa mjesto
        subs.get(0).cancel();
        await(() -> s.openCount() == 3, "oslobođeno mjesto");
        s.open(req(ALICE, null, 10));
        await(() -> node.commands().size() == 4, "četvrti tok");
        assertEquals(4, node.commands().size(), "odbijeni tok ne otvara SSH");
    }

    @Test
    void globalLimit429() throws Exception {
        node.onStream(c -> pipe());
        LogStreams s = streams();
        for (int i = 0; i < 10; i++) {
            s.open(req(new Principal("u" + i, Principal.LOCAL, null, null), null, 10)).subscribe()
                    .withSubscriber(AssertSubscriber.create(10));
        }
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> s.open(req(new Principal("u99", Principal.LOCAL, null, null), null, 10)));
        assertEquals(429, e.getResponse().getStatus());
        assertEquals(10, s.openCount());
    }

    @Test
    void timeoutAfterMaxDuration() throws Exception {
        settings = new LogStreams.Settings(Duration.ofSeconds(10), Duration.ofMillis(200), Duration.ofSeconds(15),
                10, 3);
        PipeStream p = pipe();
        node.onStream(c -> p);
        AssertSubscriber<LogEvent> sub = streams().open(req(ALICE, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(10));
        assertEquals(List.of(LogEvent.end(LogEvent.TIMEOUT)), completed(sub));
        await(() -> p.closed.get() && node.closes() == 1, "zatvaranje");
    }

    @Test
    void pingWhileQuiet() throws Exception {
        settings = new LogStreams.Settings(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMillis(50),
                10, 3);
        node.onStream(c -> pipe());
        AssertSubscriber<LogEvent> sub = streams().open(req(ALICE, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(10));
        await(() -> sub.getItems().contains(LogEvent.ping()), "ping");
        sub.cancel();
    }

    @Test
    void cancelClosesExecutor() throws Exception {
        PipeStream p = pipe();
        node.onStream(c -> p);
        LogStreams s = streams();
        AssertSubscriber<LogEvent> sub = s.open(req(ALICE, null, 10)).subscribe()
                .withSubscriber(AssertSubscriber.create(10));
        p.write("web-app-1 | 2026-11-12T10:00:00Z a\n");
        await(() -> sub.getItems().size() == 1, "redak");
        sub.cancel();
        await(() -> p.closed.get() && node.closes() == 1, "zatvaranje toka i izvršitelja");
        assertEquals(0, s.openCount());
    }

    @Test
    void nodeDownSendsEnd() throws Exception {
        nodeDown.set(true);
        LogStreams s = streams();
        assertEquals(List.of(LogEvent.end(LogEvent.NODE_UNAVAILABLE)), completed(s.open(req(ALICE, null, 10))
                .subscribe().withSubscriber(AssertSubscriber.create(10))));
        // node radi, ali naredba toka se ne može pokrenuti
        nodeDown.set(false);
        node.onStream(c -> {
            throw new IllegalStateException("Pokretanje toka naredbe nije uspjelo");
        });
        assertEquals(List.of(LogEvent.end(LogEvent.NODE_UNAVAILABLE)), completed(s.open(req(ALICE, null, 10))
                .subscribe().withSubscriber(AssertSubscriber.create(10))));
        await(() -> node.closes() == 1, "zatvaranje izvršitelja");
        assertEquals(0, s.openCount());
    }

    @Test
    void parseKeepsTextWithBarsAndOddPrefixes() {
        assertEquals(LogEvent.line("web-app-1", "", "a | b"), LogStreams.parse("web-app-1 | a | b"));
        assertEquals(LogEvent.line("", "", "x y | z"), LogStreams.parse("x y | z"));
        assertEquals(LogEvent.line("c", "2026-11-12T10:00:00+02:00", ""), LogStreams.parse("c | 2026-11-12T10:00:00+02:00"));
    }

    /** Rezervacija koja je istekla prije pretplate: tok se ne otvara izvan granica, nego završava s {@code limit}. */
    @Test
    void evictedReservationEndsWithLimit() {
        node.onStream(c -> pipe());
        LogStreams s = streams();
        s.unstartedTtl = Duration.ofNanos(-1);
        Multi<LogEvent> stale = s.open(req(ALICE, null, 10));
        // sljedeća rezervacija izbaci onu koju nitko nije pretplatio
        s.open(req(new Principal("bob", Principal.LOCAL, null, null), null, 10));
        assertEquals(1, s.openCount());
        assertEquals(List.of(LogEvent.end(LogEvent.LIMIT)),
                completed(stale.subscribe().withSubscriber(AssertSubscriber.create(10))));
        assertEquals(List.of(), node.commands());
        assertEquals(1, s.openCount());
    }

    @Test
    void auditFailureReleasesSlot() {
        org.mockito.Mockito.doThrow(new IllegalStateException("baza zaključana")).when(audit)
                .record(any(), any(), any(), any(), any());
        LogStreams s = streams();
        assertThrows(IllegalStateException.class, () -> s.open(req(ALICE, null, 10)));
        assertEquals(0, s.openCount());
        assertEquals(List.of(), node.commands());
    }

    @Test
    void droppedConnectionIsNodeUnavailable() {
        node.onStream(c -> new LineStream() {
            final BufferedReader r = new BufferedReader(new java.io.StringReader("web-app-1 | x\n"));

            @Override
            public BufferedReader reader() {
                return r;
            }

            @Override
            public boolean exitedNormally() {
                return false;
            }

            @Override
            public void close() {}
        });
        assertEquals(List.of(LogEvent.line("web-app-1", "", "x"), LogEvent.end(LogEvent.NODE_UNAVAILABLE)),
                completed(streams().open(req(ALICE, null, 10)).subscribe().withSubscriber(AssertSubscriber.create(10))));
    }

    @Test
    void multiIsSingleUse() {
        node.onStream(c -> RecordingExecutor.textStream("a\n"));
        Multi<LogEvent> m = streams().open(req(ALICE, null, 10));
        completed(m.subscribe().withSubscriber(AssertSubscriber.create(10)));
        AssertSubscriber<LogEvent> second = m.subscribe().withSubscriber(AssertSubscriber.create(10));
        second.awaitCompletion(Duration.ofSeconds(2));
        assertEquals(List.of(), second.getItems());
        assertEquals(1, node.commands().size());
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
