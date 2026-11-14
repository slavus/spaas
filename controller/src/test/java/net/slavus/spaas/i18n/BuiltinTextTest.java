package net.slavus.spaas.i18n;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.slavus.spaas.provision.ProfileStore;
import net.slavus.spaas.templates.TemplateStore;
import org.junit.jupiter.api.Test;

/**
 * GUI prikazuje opise ugrađenih profila i predložaka iz kataloga po id-u kad opis s poslužitelja odgovara zadanom
 * ({@code webui/src/lib/builtinText.ts}); zadani opisi u GUI-ju moraju biti točno oni iz resursa poslužitelja.
 */
class BuiltinTextTest {

    static final Path GUI = Path.of("src/main/webui/src/lib/builtinText.ts");

    @Test
    void guiKnowsBuiltinDescriptions() throws IOException {
        // bez obzira na prelamanje i navodnike koje postavi formatter
        String ts = Files.readString(GUI).replaceAll(":\\s+", ": ").replace('"', '\'');
        for (String name : ProfileStore.BUILTIN) {
            String entry = name + ": '" + ProfileStore.builtin(name).description() + "'";
            assertTrue(ts.contains(entry), "builtinText.ts nema " + entry);
        }
        for (String id : TemplateStore.BUILTIN) {
            String entry = id + ": '" + TemplateStore.builtin(id).description() + "'";
            assertTrue(ts.contains(entry), "builtinText.ts nema " + entry);
        }
    }
}
