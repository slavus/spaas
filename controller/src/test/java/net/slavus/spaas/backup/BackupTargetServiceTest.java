package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;

class BackupTargetServiceTest {

    /** Lozinka u adresi bi završila u gitu i u resticovim porukama: odbija se i kad sadrži {@code /} ili {@code @}. */
    @Test
    void passwordInUrlIsRejectedInAnyForm() {
        for (String url : List.of(
                "rest:https://user:pw@backup.example.hr/",
                "rest:http://u:p@h:8000/",
                "rest:https://user:pa/ss@backup.example.hr/",
                "rest:https://user:p@ss@backup.example.hr/",
                "rest:https://user:@backup.example.hr/",
                "s3:https://AKIA:secret@host/bucket",
                "s3:https://AKIA:se/cr+et@host/bucket",
                "s3:https://AKIA:se@cr/et@host/bucket",
                "s3:AKIA:secret@s3.amazonaws.com/bucket",
                // lozinka sa '/' iza koje su znamenke izgleda kao host:port, ipak je lozinka
                "rest:https://admin:2024/x@host/",
                "rest:https://admin:2024@host/",
                // odluka: '@' u putanji iza host:port se ne razlikuje od lozinke; u putanji treba pisati %40
                "rest:https://backup.example.hr:8000/path@x")) {
            assertTrue(BackupTargetService.credentialsInUrl(url), url);
            ValidationException e = assertThrows(ValidationException.class,
                    () -> BackupTargetService.validate(new BackupTarget(null, url, null, false)), url);
            assertEquals("BACKUP_TARGET_CREDENTIALS_IN_URL", e.violations().getFirst().code(), url);
        }
    }

    @Test
    void plainHostUrlsAreAccepted() {
        for (String url : List.of(
                "rest:https://backup.example.hr/",
                "rest:https://backup.example.hr:8000/",
                "rest:https://user@backup.example.hr/",
                "rest:http://10.0.0.5:8000/repo",
                "rest:https://backup.example.hr/path@x",
                "rest:https://backup.example.hr:8000/path%40x",
                "rest:https://user@backup.example.hr:8000/",
                "s3:https://fsn1.your-objectstorage.com/bucket",
                "s3:https://s3.example.hr:9000/bucket/pod/put",
                "s3:s3.amazonaws.com/bucket")) {
            assertFalse(BackupTargetService.credentialsInUrl(url), url);
            assertEquals(url, BackupTargetService.validate(new BackupTarget(null, url, null, false)).url(), url);
        }
    }

    /** Javni host ključ github.com (objavljen), otisak SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU. */
    static final String HOST_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";
    static final String HOST_KEY_FINGERPRINT = "SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU";
    static final String STORAGE_BOX = "sftp:u123456@u123456.your-storagebox.de:/spaas";

    /**
     * SFTP cilj prihvaća se samo s potvrđenim host ključem (dohvaćen probom i potvrđen u GUI-ju, kao kod dodavanja
     * noda): bez ključa nema auto-prihvaćanja. Korisnik i host ne smiju ubaciti opcije ni naredbe u ssh.
     */
    @Test
    void sftpAcceptedOnlyWithPinnedHostKey() {
        ValidationException missing = assertThrows(ValidationException.class,
                () -> BackupTargetService.validate(new BackupTarget(null, STORAGE_BOX, null, false, null)));
        assertEquals("BACKUP_TARGET_HOST_KEY_MISSING", missing.violations().getFirst().code());
        for (String bad : List.of(HOST_KEY_FINGERPRINT, "ssh-ed25519 nije-base64!", HOST_KEY + "\nssh-rsa AAAA",
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMq", "ssh-ed25519")) {
            ValidationException e = assertThrows(ValidationException.class, () -> BackupTargetService.validate(
                    new BackupTarget(null, STORAGE_BOX, null, false, bad)), bad);
            assertEquals("BACKUP_TARGET_HOST_KEY_INVALID", e.violations().getFirst().code(), bad);
        }

        BackupTarget ok = BackupTargetService.validate(
                new BackupTarget(null, STORAGE_BOX, null, false, "  " + HOST_KEY + " komentar\n"));
        assertEquals("sftp", ok.type());
        assertEquals(STORAGE_BOX, ok.url());
        assertEquals(HOST_KEY, ok.sftpHostKey(), "ključ bez komentara i razmaka");

        List<String> injected = new ArrayList<>(List.of(
                "sftp:-oProxyCommand=sh@host.example:/p",
                "sftp:u;id@host.example:/p",
                "sftp:u@-oProxyCommand=x:/p",
                "sftp:u@h$(id):/p",
                "sftp:u@h`id`:/p",
                "sftp:u 'x@host.example:/p",
                "sftp:host.example:/p",
                "sftp://u@host.example:99999/p",
                "sftp://u@host.example:0/p",
                "sftp:u@host.example:/p\nx",
                "sftp:u@host.example:"));
        for (String url : injected) {
            ValidationException e = assertThrows(ValidationException.class, () -> BackupTargetService.validate(
                    new BackupTarget(null, url, null, false, HOST_KEY)), url);
            assertEquals("BACKUP_TARGET_INVALID", e.violations().getFirst().code(), url);
        }

        // ključ uz ne-sftp cilj nema značenja i ne sprema se
        assertEquals(null, BackupTargetService.validate(
                new BackupTarget(null, "s3:https://s3.example.hr/b", null, false, HOST_KEY)).sftpHostKey());
    }

    @Test
    void sftpPortFromUrlStorageBoxDefaultsTo23() {
        assertEquals(new SftpTarget("u1", "u1.your-storagebox.de", 23),
                SftpTarget.parse("sftp:u1@u1.your-storagebox.de:/spaas"));
        assertEquals(new SftpTarget("u1", "u1.your-storagebox.de", 23),
                SftpTarget.parse("sftp://u1@u1.your-storagebox.de/spaas"));
        assertEquals(new SftpTarget("backup", "backup.example.hr", 22),
                SftpTarget.parse("sftp:backup@backup.example.hr:/srv/restic"));
        assertEquals(new SftpTarget("backup", "10.0.0.5", 2222),
                SftpTarget.parse("sftp://backup@10.0.0.5:2222//srv/restic"));
        // repozitorij servisa ima isti host i port kao cilj
        assertEquals(SftpTarget.parse(STORAGE_BOX), SftpTarget.parse(STORAGE_BOX + "/spaas/alfa"));
    }

    /**
     * {@code sftp:u@host:23:/p} restic bi shvatio kao put {@code 23:/p} na portu 22: odbija se s uputom na oblik
     * {@code sftp://u@host:23/p}. IPv6 literal nije podržan.
     */
    @Test
    void portInScpFormRejectedWithHint() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> SftpTarget.parse("sftp:u1@backup.example.hr:23:/spaas"));
        assertTrue(e.getMessage().contains("sftp://u1@backup.example.hr:<port>/put"), e.getMessage());
        ValidationException v = assertThrows(ValidationException.class, () -> BackupTargetService.validate(
                new BackupTarget(null, "sftp:u1@backup.example.hr:2222:/spaas", null, false, HOST_KEY)));
        assertEquals("BACKUP_TARGET_INVALID", v.violations().getFirst().code());
        assertTrue(v.violations().getFirst().message().contains("sftp://"), v.violations().getFirst().message());
        assertThrows(IllegalArgumentException.class, () -> SftpTarget.parse("sftp://u1@[::1]:22/spaas"));
    }

    /** Proba vraća otisak (za potvrdu) i sam ključ (za known_hosts); host i port su iz adrese. */
    @Test
    void probeReturnsFingerprintAndKeyOnPortFromUrl() throws Exception {
        var key = PublicKeyEntry.parsePublicKeyEntry(HOST_KEY).resolvePublicKey(null, java.util.Map.of(), null);
        List<String> asked = new ArrayList<>();
        BackupTargetService.SftpProbe p = BackupTargetService.probeSftp(STORAGE_BOX, (host, port) -> {
            asked.add(host + ":" + port);
            return key;
        });
        assertEquals(List.of("u123456.your-storagebox.de:23"), asked);
        assertEquals(HOST_KEY_FINGERPRINT, p.fingerprint());
        assertEquals(HOST_KEY, p.hostKey());
        assertThrows(ValidationException.class, () -> BackupTargetService.probeSftp("s3:https://x/b", (h, port) -> key));
    }
}
