package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JGitConfigIsolationTest {

    /** SystemReader kao u kontejneru: korisnička, sistemska i JGit konfiguracija su datoteke u {@code home}. */
    private static SystemReader readerWithHome(Path home) {
        return new SystemReader.Delegate(SystemReader.getInstance()) {
            @Override
            public FileBasedConfig openUserConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, home.resolve(".gitconfig").toFile(), fs);
            }

            @Override
            public FileBasedConfig openSystemConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, home.resolve("etc-gitconfig").toFile(), fs);
            }

            @Override
            public FileBasedConfig openJGitConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, home.resolve(".config/jgit/config").toFile(), fs);
            }
        };
    }

    @Test
    void jgitConfigIsNeverWrittenToDisk(@TempDir Path home) throws Exception {
        SystemReader reader = JGitConfigIsolation.isolated(readerWithHome(home));
        // JGit sprema izmjerenu rezoluciju vremena datotečnog sustava u ~/.config/jgit/config; u kontejneru (korisnik
        // 1001 bez doma, HOME=/) to ne uspije i ostavi upozorenje u logu
        StoredConfig jgit = reader.getJGitConfig();
        jgit.setString("filesystem", "x", "timestampResolution", "1 ms");
        jgit.save();
        try (Stream<Path> files = Files.walk(home)) {
            assertEquals(1, files.count(), "u domu nema datoteka: " + home);
        }
    }

    @Test
    void hostGitConfigIsIgnored(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(".gitconfig"), "[core]\n\tautocrlf = true\n[user]\n\tname = host\n");
        Files.writeString(home.resolve("etc-gitconfig"), "[core]\n\tfilemode = false\n");
        SystemReader reader = JGitConfigIsolation.isolated(readerWithHome(home));
        assertNull(reader.getUserConfig().getString("user", null, "name"));
        assertNull(reader.getUserConfig().getString("core", null, "autocrlf"));
        assertNull(reader.getSystemConfig().getString("core", null, "filemode"));
    }

    @Test
    void installIsIdempotent() {
        SystemReader before = SystemReader.getInstance();
        try {
            JGitConfigIsolation.install();
            SystemReader once = SystemReader.getInstance();
            JGitConfigIsolation.install();
            assertSame(once, SystemReader.getInstance());
            File f = once.openJGitConfig(null, FS.DETECTED).getFile();
            assertNull(f, "JGit konfiguracija nema datoteku");
        } finally {
            SystemReader.setInstance(before);
        }
    }
}
