package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class ImageEnsureTest {

    static final String IMAGE = "ghcr.io/slavus/spaas-node:0.6.0";
    static final Map<String, byte[]> CONTEXT = Map.of(
            "Dockerfile", "FROM alpine\n".getBytes(StandardCharsets.UTF_8),
            "entrypoint.sh", "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));

    /** Kontekst koji broji čitanja: učitava se samo kad build stvarno treba. */
    static final class CountingContext implements Supplier<Map<String, byte[]>> {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Map<String, byte[]> get() {
            calls.incrementAndGet();
            return CONTEXT;
        }
    }

    @Test
    void presentImageUsed() {
        RecordingExecutor ex = new RecordingExecutor().strict()
                .when("docker image inspect", new ExecResult(0, "", ""));
        CountingContext ctx = new CountingContext();

        assertEquals(ImageEnsure.Outcome.PRESENT, ImageEnsure.ensure(ex, IMAGE, ctx, s -> {}));

        assertEquals(List.of("docker image inspect '" + IMAGE + "' >/dev/null"), ex.commands());
        assertEquals(0, ctx.calls.get(), "kontekst se ne čita kad image postoji");
        assertEquals(List.of(), ex.unknown());
    }

    @Test
    void pullsWhenMissing() {
        RecordingExecutor ex = new RecordingExecutor().strict()
                .when("docker image inspect", new ExecResult(1, "", "Error: No such image"))
                .when("docker pull", new ExecResult(0, "", ""));
        CountingContext ctx = new CountingContext();
        List<String> log = new ArrayList<>();

        assertEquals(ImageEnsure.Outcome.PULLED, ImageEnsure.ensure(ex, IMAGE, ctx, log::add));

        assertEquals(2, ex.commands().size(), ex.commands().toString());
        assertEquals("timeout 300 docker pull -q '" + IMAGE + "'", ex.commands().get(1));
        assertEquals(0, ctx.calls.get());
        assertTrue(ex.writes().isEmpty(), "pull ne piše build kontekst");
        assertEquals(List.of(), ex.unknown());
    }

    @Test
    void buildsWhenPullFails() {
        RecordingExecutor ex = new RecordingExecutor().strict()
                .when("docker image inspect", new ExecResult(1, "", "Error: No such image"))
                .when("docker pull", new ExecResult(1, "", "denied: requested access to the resource is denied"))
                .when("mkdir -p", new ExecResult(0, "", ""))
                .when("docker build", new ExecResult(0, "Successfully tagged\n", ""));
        CountingContext ctx = new CountingContext();
        List<String> log = new ArrayList<>();

        assertEquals(ImageEnsure.Outcome.BUILT, ImageEnsure.ensure(ex, IMAGE, ctx, log::add));

        String dir = ImageEnsure.buildDir(IMAGE);
        assertEquals("/etc/spaas/image-build/spaas-node", dir);
        assertEquals(1, ctx.calls.get());
        assertEquals(List.of(dir + "/Dockerfile", dir + "/entrypoint.sh"),
                ex.writes().stream().map(RecordingExecutor.Event::path).sorted().toList());
        assertEquals("644", ex.writes().stream().filter(w -> w.path().endsWith("/Dockerfile")).findFirst()
                .orElseThrow().mode());
        assertEquals("755", ex.writes().stream().filter(w -> w.path().endsWith("/entrypoint.sh")).findFirst()
                .orElseThrow().mode());
        String build = ex.commands().get(ex.commands().size() - 1);
        assertEquals("docker build -t '" + IMAGE + "' '" + dir + "'", build);
        assertTrue(String.join("\n", log).contains("denied"), "razlog neuspjelog pulla ide u log: " + log);
        assertEquals(List.of(), ex.unknown());
    }

    @Test
    void pullTimeoutFallsBackToBuild() {
        // 124: izlaz naredbe timeout na nodeu
        RecordingExecutor byExit = new RecordingExecutor()
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(124, "", ""));
        assertEquals(ImageEnsure.Outcome.BUILT, ImageEnsure.ensure(byExit, IMAGE, () -> CONTEXT, s -> {}));
        assertTrue(byExit.commands().stream().anyMatch(c -> c.startsWith("docker build")), byExit.commands().toString());

        // rok SSH izvršitelja (veza visi): iznimka, pa ipak build
        RecordingExecutor byTimeout = new RecordingExecutor()
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when(c -> c.contains("docker pull"), () -> {
                    throw new IllegalStateException("Naredba nije završila u roku od PT5M10S");
                });
        assertEquals(ImageEnsure.Outcome.BUILT, ImageEnsure.ensure(byTimeout, IMAGE, () -> CONTEXT, s -> {}));
        assertTrue(byTimeout.commands().stream().anyMatch(c -> c.startsWith("docker build")));
    }

    @Test
    void errorsCombined() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker image inspect", new ExecResult(1, "", "Error: No such image"))
                .when("docker pull", new ExecResult(1, "", "manifest unknown"))
                .when("docker build", new ExecResult(1, "", "failed to solve: alpine: i/o timeout"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ImageEnsure.ensure(ex, IMAGE, () -> CONTEXT, s -> {}));

        String m = e.getMessage();
        assertTrue(m.contains(IMAGE), m);
        assertTrue(m.contains("manifest unknown"), m);
        assertTrue(m.contains("i/o timeout"), m);
        assertTrue(m.indexOf("manifest unknown") < m.indexOf("i/o timeout"), "redom koraka: " + m);
    }

    @Test
    void invalidImageRefused() {
        RecordingExecutor ex = new RecordingExecutor();
        assertThrows(IllegalArgumentException.class,
                () -> ImageEnsure.ensure(ex, "spaas/node:0.6.0; rm -rf /", () -> CONTEXT, s -> {}));
        assertEquals(List.of(), ex.commands());
    }

    static final String SHA = "a".repeat(64);
    static final String LABEL_CMD = "docker image inspect -f '{{index .Config.Labels \"net.slavus.spaas.context-sha256\"}}'";

    /** Povučeni image s labelom sha konteksta jednakom ugrađenom se koristi; ishod i razlog idu u detalj koraka. */
    @Test
    void pulledImageWithMatchingContextLabelUsed() {
        RecordingExecutor ex = new RecordingExecutor().strict()
                .when("docker image inspect '", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(0, "", ""))
                .when(LABEL_CMD, new ExecResult(0, SHA + "\n", ""));

        ImageEnsure.Result r = ImageEnsure.ensure(ex, IMAGE, SHA, () -> CONTEXT, s -> {});

        assertEquals(ImageEnsure.Outcome.PULLED, r.outcome());
        assertEquals("povučen iz registryja", r.detail());
        assertTrue(ex.commands().stream().noneMatch(c -> c.startsWith("docker build")), ex.commands().toString());
        assertEquals(List.of(), ex.unknown());
    }

    /**
     * Tag u registryju s drugim sha konteksta (izmjena images/node bez novog taga): povučeni image se ne koristi, nego
     * se gradi iz ugrađenog konteksta, s labelom ugrađenog sha.
     */
    @Test
    void pulledImageWithOtherContextLabelRebuilt() {
        for (String label : List.of("b".repeat(64), "<no value>", "")) {
            RecordingExecutor ex = new RecordingExecutor()
                    .when("docker image inspect '", new ExecResult(1, "", "No such image"))
                    .when("docker pull", new ExecResult(0, "", ""))
                    .when(LABEL_CMD, new ExecResult(0, label + "\n", ""));
            List<String> log = new ArrayList<>();

            ImageEnsure.Result r = ImageEnsure.ensure(ex, IMAGE, SHA, () -> CONTEXT, log::add);

            assertEquals(ImageEnsure.Outcome.BUILT, r.outcome(), label);
            assertTrue(r.detail().contains("sha konteksta"), r.detail());
            // povučeni image ne ostaje pod tagom (neuspio build inače ostavlja PRESENT s tuđim kontekstom)
            int rm = ex.commands().indexOf("docker image rm '" + IMAGE + "'");
            int b = ex.commands().size() - 1;
            assertTrue(rm >= 0 && rm < b, ex.commands().toString());
            String build = ex.commands().get(ex.commands().size() - 1);
            assertEquals("docker build --label 'net.slavus.spaas.context-sha256=" + SHA + "' -t '" + IMAGE + "' '"
                    + ImageEnsure.buildDir(IMAGE) + "'", build);
        }
    }

    /** Neuspjeli pull: razlog je u detalju koraka (ne samo u DEBUG logu). */
    @Test
    void pullFailureReasonInDetail() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker image inspect '", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(1, "", "unauthorized: authentication required"));
        ImageEnsure.Result r = ImageEnsure.ensure(ex, IMAGE, SHA, () -> CONTEXT, s -> {});
        assertEquals(ImageEnsure.Outcome.BUILT, r.outcome());
        assertTrue(r.detail().startsWith("izgrađen iz ugrađenog konteksta"), r.detail());
        assertTrue(r.detail().contains("unauthorized"), r.detail());

        RecordingExecutor present = new RecordingExecutor().when("docker image inspect '", new ExecResult(0, "", ""));
        assertEquals("već postoji", ImageEnsure.ensure(present, IMAGE, SHA, () -> CONTEXT, s -> {}).detail());
    }
}
