package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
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
}
