package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Optional;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UserPrefsTest {

    @TempDir
    Path tmp;

    @Test
    void roundTrip() {
        Path db = tmp.resolve("t.db");
        UserPrefs prefs = new UserPrefs(TestDb.create(db));
        assertEquals(Optional.empty(), prefs.lang("ana"));

        prefs.setLang("ana", "de");
        prefs.setLang("ldap-ivan", "ja");
        prefs.setLang("ana", "ar");

        // nova instanca nad istom bazom (restart kontrolera); lokalni i LDAP korisnici u istoj tablici
        org.sqlite.SQLiteDataSource same = new org.sqlite.SQLiteDataSource();
        same.setUrl("jdbc:sqlite:" + db);
        UserPrefs restarted = new UserPrefs(same);
        assertEquals(Optional.of("ar"), restarted.lang("ana"));
        assertEquals(Optional.of("ja"), restarted.lang("ldap-ivan"));
        assertEquals(Optional.empty(), restarted.lang("nitko"));
    }
}
