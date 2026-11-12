package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class LimitedOutputTest {

    @Test
    void streamStopsAboveLimitAndClosesChannelOnce() {
        var out = new SshNodeExecutor.LimitedOutputStream(10);
        AtomicInteger closed = new AtomicInteger();
        out.onExceeded = closed::incrementAndGet;

        out.write(new byte[8], 0, 8);
        assertFalse(out.exceeded());
        assertThrows(java.io.UncheckedIOException.class, () -> out.write(new byte[3], 0, 3));
        assertThrows(java.io.UncheckedIOException.class, () -> out.write(1));

        assertTrue(out.exceeded());
        assertEquals(1, closed.get());
        // ništa iznad granice nije u memoriji
        assertEquals(8, out.size());
    }

    @Test
    void defaultCappedExecRejectsLargeOutput() {
        RecordingExecutor ex = new RecordingExecutor().when("velik", new net.slavus.spaas.node.ExecResult(0,
                "x".repeat(11), "")).when("mali", new ExecResult(0, "x".repeat(10), ""));

        assertEquals(10, ex.exec("mali", Duration.ofSeconds(1), 10).stdout().length());
        OutputTooLargeException e = assertThrows(OutputTooLargeException.class,
                () -> ex.exec("velik", Duration.ofSeconds(1), 10));
        assertEquals(10, e.limit());
    }
}
