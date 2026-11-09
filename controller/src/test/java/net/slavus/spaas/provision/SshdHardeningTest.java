package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class SshdHardeningTest {

    static final String STEP = "bash /etc/spaas/bootstrap.sh --step sshd";
    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\nlogingracetime 120\n";

    static Map<String, String> base() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("PasswordAuthentication", "no");
        m.put("KbdInteractiveAuthentication", "no");
        m.put("PermitRootLogin", "prohibit-password");
        m.put("MaxAuthTries", "3");
        m.put("LoginGraceTime", "30s");
        return m;
    }

    @Test
    void sshdHardeningRevertsWhenNewSessionFails() {
        // bez prethodnog drop-ina: povratak ga briše
        RecordingExecutor old = new RecordingExecutor();
        List<String> log = new ArrayList<>();
        var e = assertThrows(IllegalStateException.class, () -> SshdHardening.apply(old, () -> {
            throw new IllegalStateException("Connection refused");
        }, STEP, base(), log::add));
        assertTrue(e.getMessage().contains("vraćen"), e.getMessage());
        assertTrue(e.getMessage().contains("Connection refused"), e.getMessage());
        assertEquals(List.of(STEP, SshdHardening.RELOAD, "rm -f " + SshdHardening.DROPIN, "sshd -t",
                SshdHardening.RELOAD), old.commands(), "povratak ide kroz staru, još otvorenu sesiju");

        // s prethodnim drop-inom: povratak vraća njegov sadržaj
        byte[] previous = "# spaas\nMaxAuthTries 6\n".getBytes(StandardCharsets.UTF_8);
        RecordingExecutor withPrev = new RecordingExecutor().seed(SshdHardening.DROPIN, previous);
        RecordingExecutor freshFails = new RecordingExecutor().when("true", new ExecResult(255, "", "denied"));
        assertThrows(IllegalStateException.class, () -> SshdHardening.apply(withPrev, () -> freshFails, STEP, base(),
                log::add));
        assertEquals(List.of(STEP, SshdHardening.RELOAD, "sshd -t", SshdHardening.RELOAD), withPrev.commands());
        assertEquals(1, withPrev.writes().size());
        assertEquals(SshdHardening.DROPIN, withPrev.writes().get(0).path());
        assertArrayEquals(previous, withPrev.writes().get(0).content());
        assertEquals("600", withPrev.writes().get(0).mode());
    }

    @Test
    void sshdHardeningKeepsConfigWhenNewSessionWorks() {
        RecordingExecutor old = new RecordingExecutor();
        RecordingExecutor fresh = new RecordingExecutor().when("sshd -T", new ExecResult(0, HARDENED, ""));
        List<String> log = new ArrayList<>();
        SshdHardening.apply(old, () -> fresh, STEP, base(), log::add);
        assertEquals(List.of(STEP, SshdHardening.RELOAD), old.commands(), "bez povratka");
        assertTrue(old.writes().isEmpty());
        assertEquals(List.of("true", "sshd -T"), fresh.commands(), "nova sesija i sshd -T kroz nju");
    }

    @Test
    void effectiveValuesMustMatchProfileButNoRevert() {
        RecordingExecutor old = new RecordingExecutor();
        // 50-cloud-init.conf ili Match blok nadjačava drop-in
        RecordingExecutor fresh = new RecordingExecutor().when("sshd -T",
                new ExecResult(0, HARDENED.replace("passwordauthentication no", "passwordauthentication yes"), ""));
        var e = assertThrows(IllegalStateException.class,
                () -> SshdHardening.apply(old, () -> fresh, STEP, base(), s -> {}));
        assertTrue(e.getMessage().contains("passwordauthentication je 'yes', profil traži 'no'"), e.getMessage());
        assertEquals(List.of(STEP, SshdHardening.RELOAD), old.commands(), "pristup radi: nema povratka");
    }

    @Test
    void failedStepOrReloadNeverLeavesNewConfig() {
        RecordingExecutor stepFails = new RecordingExecutor().when(STEP, new ExecResult(1, "", "sshd -t ne prolazi"));
        var e = assertThrows(IllegalStateException.class,
                () -> SshdHardening.apply(stepFails, RecordingExecutor::new, STEP, base(), s -> {}));
        assertTrue(e.getMessage().contains("sshd -t ne prolazi"), e.getMessage());
        assertEquals(List.of(STEP), stepFails.commands(), "skripta je drop-in već vratila; bez reloada");

        RecordingExecutor reloadFails = new RecordingExecutor()
                .when(c -> c.equals(SshdHardening.RELOAD), () -> new ExecResult(1, "", "nije aktivna"));
        assertThrows(IllegalStateException.class,
                () -> SshdHardening.apply(reloadFails, RecordingExecutor::new, STEP, base(), s -> {}));
        assertTrue(reloadFails.commands().contains("rm -f " + SshdHardening.DROPIN));
    }

    @Test
    void reloadDetectsSshdOrSshUnit() {
        assertTrue(SshdHardening.RELOAD.contains("systemctl reload sshd"));
        assertTrue(SshdHardening.RELOAD.contains("systemctl reload ssh;"));
    }

    @Test
    void mismatchesNormalizeLikeTheScript() {
        assertTrue(SshdHardening.mismatches(HARDENED, base()).isEmpty(), "without-password, vremena se preskaču");
        assertFalse(SshdHardening.mismatches("permitrootlogin yes\n", Map.of("PermitRootLogin", "prohibit-password"))
                .isEmpty());
        assertEquals(List.of("maxauthtries je 'nije postavljeno', profil traži '3'"),
                SshdHardening.mismatches("port 22\n", Map.of("MaxAuthTries", "3")));
    }
}
