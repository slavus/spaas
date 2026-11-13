package net.slavus.spaas.setup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.GitRemoteCheck;
import net.slavus.spaas.testsupport.TestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SSH dio čarobnjaka bez Quarkusa (MINA ključevi u Quarkus testu ruše obične testove u istom JVM-u): proba s potvrđenim
 * host ključem koristi točno taj ključ, a token se uspoređuje strogo.
 */
class SetupServiceTest {

    @TempDir Path tmp;
    SetupState state;
    SetupService service;
    List<String> checkedKeys;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(tmp.resolve("keys"));
        Files.writeString(tmp.resolve("keys/id_ed25519"), TestKeys.PRIVATE);
        state = new SetupState(Optional.empty(), tmp.resolve("state").toString(), Optional.of("token-123456789"),
                "/apps/", 2222, Optional.of("SHA256:a, SHA256:b,nije"), Optional.of(" 203.0.113.10 "));
        service = new SetupService(state, n -> {
            throw new AssertionError("proba ne smije na node");
        }, null, null, tmp.resolve("keys").toString(), false);
        checkedKeys = new ArrayList<>();
        service.hostKeys = (h, p) -> {
            throw new AssertionError("potvrđeni ključ se ne proba ponovno");
        };
        service.remoteCheck = (workDir, url, sshKey, hostKey, allowFile) -> {
            checkedKeys.add(hostKey);
            return new GitRemoteCheck.Result(false, false, false, false, true, "Auth fail");
        };
    }

    @Test
    void probeWithConfirmedKeyChecksAccessWithThatKey() {
        SetupService.RepoProbe p = service.probe(new SetupService.RepoProbeRequest(
                "git@git.example.hr:infra/klaster.git", TestKeys.PUBLIC + " komentar"));

        assertEquals(List.of(TestKeys.PUBLIC), checkedKeys);
        assertEquals(TestKeys.PUBLIC, p.hostKey());
        assertEquals(SshNodeExecutor.fingerprint(net.slavus.spaas.init.InitOptions.parseHostKey(TestKeys.PUBLIC)),
                p.fingerprint());
        assertFalse(p.reachable());
        assertTrue(p.authFailed());
    }

    @Test
    void invalidConfirmedKeyRefused() {
        ValidationException e = assertThrows(ValidationException.class, () -> service.probe(
                new SetupService.RepoProbeRequest("git@git.example.hr:x.git", "ssh-ed25519 nije-kljuc")));
        assertEquals("REMOTE_HOST_KEY_INVALID", e.violations().getFirst().code());
        assertTrue(checkedKeys.isEmpty());
    }

    /** Zahtjev koji je prošao provjeru prije nego što je prvi završio ne smije ništa mijenjati (npr. lozinku admina). */
    @Test
    void runAfterSetupDoneRefusedBeforeAnyChange() {
        state.markDone();
        SetupService.SetupRequest req = new SetupService.SetupRequest("apps.example.hr", "ops@example.hr", "internal",
                null, null, "git@git.example.hr:x.git", TestKeys.PUBLIC, "dugacka-lozinka-123", "en", "203.0.113.10");

        assertThrows(SetupService.SetupNotRequiredException.class, () -> service.run(req));
        assertTrue(checkedKeys.isEmpty(), "ni git se ne smije provjeravati");
    }

    @Test
    void stateDefaultsAndToken() {
        assertEquals("/apps", state.basePath());
        assertEquals(2222, state.edgePort());
        assertEquals(List.of("SHA256:a", "SHA256:b"), state.edgeHostKeys());
        assertTrue(state.required());
        assertTrue(state.tokenMatches("token-123456789"));
        assertFalse(state.tokenMatches("token-12345678"));
        assertFalse(state.tokenMatches(""));
        assertFalse(state.tokenMatches(null));
        // bez tokena u .env nema postavljanja ni s praznim zaglavljem
        SetupState none = new SetupState(Optional.empty(), tmp.toString(), Optional.of("  "), "../x", 0, Optional.empty(),
                Optional.of("host.docker.internal"));
        assertFalse(none.tokenMatches(""));
        assertEquals("/services", none.basePath());
        assertEquals(22, none.edgePort());
        // javna adresa iz install.sh se nudi u čarobnjaku; neispravna (npr. host.docker.internal) se ne nudi
        assertEquals("203.0.113.10", state.publicAddress());
        assertEquals("203.0.113.10", service.info().publicAddress());
        assertEquals(null, none.publicAddress());
    }
}
