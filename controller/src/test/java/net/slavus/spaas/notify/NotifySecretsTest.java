package net.slavus.spaas.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import org.junit.jupiter.api.Test;

/** {@code secrets/notify.age}: vrijednosti tajni preživljavaju zapis i čitanje (.env oblik) bez izmjene. */
class NotifySecretsTest {

    /** „Šifriranje“ bez promjene (ovdje se provjerava samo .env oblik). */
    static final AgeCrypto PLAIN = new AgeCrypto() {
        @Override
        public byte[] encrypt(byte[] plain, List<String> recipients) {
            return plain.clone();
        }

        @Override
        public byte[] decrypt(byte[] cipher, String identity) {
            return cipher.clone();
        }
    };

    @Test
    void specialCharactersRoundTrip() {
        List<String> values = List.of("lozinka s razmacima", " vodeći i prateći ", "a#b", "a #komentar", "\"navodnici\"",
                "$HOME ${X} $(id)", "back\\slash", "k=v=w", "`cmd`", "šđčćž€", "https://hooks.example.com/a?b=1&c=2#x",
                "*", "!@%^&()[]{};:,.<>/?|~", "\t tab");
        for (String v : values) {
            GitStore git = mock(GitStore.class);
            AgeIdentity id = mock(AgeIdentity.class);
            when(id.current()).thenReturn("AGE-SECRET-KEY-TEST");
            NotifySecrets s = new NotifySecrets(git, id, PLAIN);
            assertEquals(null, NotifySecrets.problem(v), v);
            byte[] cipher = s.encrypt(new NotifySecrets.Values(v, v, v), List.of("age1test")).orElseThrow();
            when(git.read(RepoPaths.notifySecret())).thenReturn(Optional.of(cipher));
            NotifySecrets.Values back = s.read();
            assertNotNull(back.smtpPassword(), v);
            assertEquals(v, back.smtpPassword(), v);
            assertEquals(v, back.webhookUrl(), v);
            assertEquals(v, back.webhookSecret(), v);
        }
        // novi red, ' i NUL se odbijaju prije spremanja
        for (String bad : List.of("a\nb", "a\rb", "it's", "a\0b")) {
            assertNotNull(NotifySecrets.problem(bad), bad);
        }
    }
}
