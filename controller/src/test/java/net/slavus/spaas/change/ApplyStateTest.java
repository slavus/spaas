package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApplyStateTest {

    @TempDir Path tmp;

    @Test
    void appliedShaSurvivesRestart() {
        Path db = tmp.resolve("t.db");
        ApplyState a = new ApplyState(TestDb.create(db));
        assertEquals(Optional.empty(), a.caddyAppliedSha(), "prije prve primjene osnovica nije poznata");

        a.setCaddyAppliedSha(Map.of("Caddyfile", "aa", "conf/sites/x.caddy", "bb"));
        a.setCaddyAppliedSha(Map.of("Caddyfile", "cc"));

        // nova instanca nad istom bazom (restart kontrolera): zadnji sažetak, bez starih putanja
        org.sqlite.SQLiteDataSource same = new org.sqlite.SQLiteDataSource();
        same.setUrl("jdbc:sqlite:" + db);
        ApplyState restarted = new ApplyState(same);
        assertEquals(Optional.of(Map.of("Caddyfile", "cc")), restarted.caddyAppliedSha());

        restarted.setCaddyAppliedSha(null);
        assertEquals(Optional.empty(), a.caddyAppliedSha());
    }
}
