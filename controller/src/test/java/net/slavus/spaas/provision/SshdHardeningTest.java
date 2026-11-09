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
    static final String DROPIN = "/etc/ssh/sshd_config.d/00-spaas.conf";
    static final String LEGACY = "/etc/ssh/sshd_config.d/50-spaas.conf";
    /** Izvorno stanje drop-inova prije prvog pokušaja (ostaje kroz nastavak pripreme). */
    static final String SAVED = "/etc/spaas/sshd-previous";
    static final String CAPTURE = "mkdir -p -m 700 " + SAVED + " && rm -f " + SAVED + "/*.conf";
    static final String DROP_CAPTURE = "rm -rf " + SAVED;
    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\nlogingracetime 120\n";
    static final byte[] PREVIOUS = "# spaas\nMaxAuthTries 6\n".getBytes(StandardCharsets.UTF_8);
    static final byte[] HARDENED_FILE = "# spaas\nPasswordAuthentication no\n".getBytes(StandardCharsets.UTF_8);

    static Map<String, String> base() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("PasswordAuthentication", "no");
        m.put("KbdInteractiveAuthentication", "no");
        m.put("PermitRootLogin", "prohibit-password");
        m.put("MaxAuthTries", "3");
        m.put("LoginGraceTime", "30s");
        return m;
    }

    static List<String> writes(RecordingExecutor ex) {
        return ex.writes().stream().map(RecordingExecutor.Event::path).toList();
    }

    static byte[] lastWrite(RecordingExecutor ex, String path) {
        var w = ex.writes().stream().filter(e -> e.path().equals(path)).toList();
        return w.isEmpty() ? null : w.get(w.size() - 1).content();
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
        assertEquals(List.of(CAPTURE, STEP, SshdHardening.RELOAD, "rm -f " + DROPIN, "sshd -t",
                SshdHardening.RELOAD), old.commands(), "povratak ide kroz staru, još otvorenu sesiju");
        assertEquals(List.of(SAVED + "/captured"), writes(old), "zapamćeno: drop-ina prije nije bilo");

        // s prethodnim drop-inom: povratak vraća njegov sadržaj
        RecordingExecutor withPrev = new RecordingExecutor().seed(DROPIN, PREVIOUS);
        RecordingExecutor freshFails = new RecordingExecutor().when("true", new ExecResult(255, "", "denied"));
        assertThrows(IllegalStateException.class, () -> SshdHardening.apply(withPrev, () -> freshFails, STEP, base(),
                log::add));
        assertEquals(List.of(CAPTURE, STEP, SshdHardening.RELOAD, "sshd -t", SshdHardening.RELOAD),
                withPrev.commands());
        assertEquals(List.of(SAVED + "/00-spaas.conf", SAVED + "/captured", DROPIN), writes(withPrev));
        assertArrayEquals(PREVIOUS, lastWrite(withPrev, DROPIN));
        assertTrue(withPrev.writes().stream().allMatch(w -> w.mode().equals("600")));
    }

    @Test
    void failedStepRestoresPreviousAndLegacyDropIn() {
        // korak SSHD pao (npr. nakon što je maknuo stari 50-spaas.conf): vraća se izvorno stanje kroz staru sesiju
        byte[] legacy = "# spaas: ojačavanje sshd-a iz profila (generirano; ne mijenjaj ručno)\nMaxAuthTries 3\n"
                .getBytes(StandardCharsets.UTF_8);
        RecordingExecutor old = new RecordingExecutor().seed(DROPIN, PREVIOUS).seed(LEGACY, legacy)
                .when(STEP, new ExecResult(1, "", "sshd -t ne prolazi"));
        var e = assertThrows(IllegalStateException.class,
                () -> SshdHardening.apply(old, RecordingExecutor::new, STEP, base(), s -> {}));
        assertTrue(e.getMessage().contains("sshd -t ne prolazi"), e.getMessage());
        assertEquals(List.of(CAPTURE, STEP, "sshd -t", SshdHardening.RELOAD), old.commands());
        assertArrayEquals(PREVIOUS, lastWrite(old, DROPIN));
        assertArrayEquals(legacy, lastWrite(old, LEGACY), "stari spaas drop-in se vraća");

        RecordingExecutor reloadFails = new RecordingExecutor()
                .when(c -> c.equals(SshdHardening.RELOAD), () -> new ExecResult(1, "", "nije aktivna"));
        assertThrows(IllegalStateException.class,
                () -> SshdHardening.apply(reloadFails, RecordingExecutor::new, STEP, base(), s -> {}));
        assertTrue(reloadFails.commands().contains("rm -f " + DROPIN));
    }

    @Test
    void resumeRestoresCapturedOriginalNotHardenedFile() {
        // prvi pokušaj je zapamtio "drop-ina nije bilo"; na nodeu je sada ojačan drop-in iz tog pokušaja
        RecordingExecutor old = new RecordingExecutor().seed(DROPIN, HARDENED_FILE)
                .seed(SAVED + "/captured", new byte[0]);
        assertThrows(IllegalStateException.class, () -> SshdHardening.apply(old, () -> {
            throw new IllegalStateException("Connection refused");
        }, STEP, base(), s -> {}));
        assertFalse(old.commands().contains(CAPTURE), "izvorno stanje se ne pamti ponovno");
        assertEquals(List.of(), writes(old), "ojačani drop-in se nikad ne smatra izvornim");
        assertEquals(List.of(STEP, SshdHardening.RELOAD, "rm -f " + DROPIN, "sshd -t", SshdHardening.RELOAD),
                old.commands());
    }

    @Test
    void sshdHardeningKeepsConfigWhenNewSessionWorks() {
        RecordingExecutor old = new RecordingExecutor();
        RecordingExecutor fresh = new RecordingExecutor().when("sshd -T", new ExecResult(0, HARDENED, ""));
        List<String> log = new ArrayList<>();
        SshdHardening.apply(old, () -> fresh, STEP, base(), log::add);
        assertEquals(List.of(CAPTURE, STEP, SshdHardening.RELOAD, DROP_CAPTURE), old.commands(),
                "bez povratka; zapamćeno stanje se briše nakon uspjeha");
        assertEquals(List.of(SAVED + "/captured"), writes(old));
        assertEquals(List.of("true", "sshd -T"), fresh.commands(), "nova sesija i sshd -T kroz nju");
    }

    /**
     * RHEL: reload sshd-a je SIGHUP i sshd se ponovno pokreće (re-exec), pa port nakratko odbija veze. Nova sesija
     * odmah nakon reloada dobije "Connection refused" iako je konfiguracija ispravna (ProvisionE2EIT na Rocky 9).
     * Odbijena TCP veza se kratko ponavlja; svaka druga greška (prijava, naredba) i dalje odmah vraća drop-in.
     */
    @Test
    void newSessionRetriedWhileSshdRestartsAfterReload() {
        RecordingExecutor old = new RecordingExecutor();
        RecordingExecutor fresh = new RecordingExecutor().when("sshd -T", new ExecResult(0, HARDENED, ""));
        int[] attempts = {0};
        SshdHardening.apply(old, () -> {
            if (++attempts[0] < 3) {
                throw new IllegalStateException("SSH povezivanje nije uspjelo",
                        new java.net.ConnectException("Connection refused"));
            }
            return fresh;
        }, STEP, base(), s -> {}, java.time.Duration.ofSeconds(5), java.time.Duration.ofMillis(1));
        assertEquals(3, attempts[0]);
        assertEquals(List.of(CAPTURE, STEP, SshdHardening.RELOAD, DROP_CAPTURE), old.commands(), "bez povratka");

        // sshd ne prihvaća veze ni nakon roka: povratak kroz staru sesiju
        RecordingExecutor never = new RecordingExecutor();
        var e = assertThrows(IllegalStateException.class, () -> SshdHardening.apply(never, () -> {
            throw new IllegalStateException("x", new java.net.ConnectException("Connection refused"));
        }, STEP, base(), s -> {}, java.time.Duration.ofMillis(20), java.time.Duration.ofMillis(1)));
        assertTrue(e.getMessage().contains("vraćen"), e.getMessage());
        assertTrue(never.commands().contains("rm -f " + DROPIN));

        // greška prijave se ne ponavlja
        RecordingExecutor auth = new RecordingExecutor();
        int[] tries = {0};
        assertThrows(IllegalStateException.class, () -> SshdHardening.apply(auth, () -> {
            tries[0]++;
            throw new IllegalStateException("prijava ključem nije uspjela");
        }, STEP, base(), s -> {}, java.time.Duration.ofSeconds(5), java.time.Duration.ofMillis(1)));
        assertEquals(1, tries[0]);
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
        assertFalse(old.commands().contains("rm -f " + DROPIN), "pristup radi: nema povratka");
        assertFalse(old.commands().contains("sshd -t"));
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
