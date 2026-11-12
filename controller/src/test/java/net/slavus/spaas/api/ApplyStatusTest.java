package net.slavus.spaas.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import javax.sql.DataSource;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Neuspjela primjena preživi restart kontrolera (pažnja apply-failed ne nestaje, nema lažnog „riješeno“). */
class ApplyStatusTest {

    @TempDir
    Path tmp;

    @Test
    void failureSurvivesRestart() {
        DataSource ds = TestDb.create(tmp.resolve("t.db"));
        ApplyStatus before = new ApplyStatus(ds);
        before.record("web", false);
        before.record("api", false);
        before.record("api", true);
        ApplyStatus after = new ApplyStatus(ds); // novi proces
        assertTrue(after.failed("web"));
        assertFalse(after.failed("api"));
        after.record("web", true);
        assertFalse(new ApplyStatus(ds).failed("web"));
        // novi servis istog imena bez primjene ne nasljeđuje stari neuspjeh
        after.record("stari", false);
        after.forget("stari");
        assertFalse(new ApplyStatus(ds).failed("stari"));
    }
}
