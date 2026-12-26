package net.slavus.spaas.repo;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

/**
 * JGit bez git konfiguracije domaćina: korisnička ({@code ~/.gitconfig}), sistemska ({@code /etc/gitconfig}) i JGitova
 * ({@code ~/.config/jgit/config}) konfiguracija su prazne i samo u memoriji. Kontroler u kontejneru radi kao korisnik
 * 1001 bez doma ({@code HOME=/}), pa JGit pri spremanju izmjerene rezolucije vremena datotečnog sustava nije mogao
 * stvoriti {@code /.config/jgit/config} i to je završavalo upozorenjem u logu. Ponašanje repoa time ne ovisi ni o
 * git postavkama računala na kojem kontroler radi (npr. {@code core.autocrlf} u razvoju).
 */
public final class JGitConfigIsolation {

    private JGitConfigIsolation() {}

    /** SystemReader koji sve ostalo (okolina, vrijeme, ime računala) uzima od {@code base}. */
    static SystemReader isolated(SystemReader base) {
        return new Isolated(base);
    }

    /** Postavlja izolirani SystemReader za cijeli JVM (ponovni poziv ne mijenja ništa). */
    public static synchronized void install() {
        SystemReader current = SystemReader.getInstance();
        if (!(current instanceof Isolated)) SystemReader.setInstance(isolated(current));
    }

    private static final class Isolated extends SystemReader.Delegate {

        Isolated(SystemReader base) {
            super(base);
        }

        @Override
        public FileBasedConfig openUserConfig(Config parent, FS fs) {
            return new MemoryConfig(parent, fs);
        }

        @Override
        public FileBasedConfig openSystemConfig(Config parent, FS fs) {
            return new MemoryConfig(parent, fs);
        }

        @Override
        public FileBasedConfig openJGitConfig(Config parent, FS fs) {
            return new MemoryConfig(parent, fs);
        }
    }

    /** Konfiguracija bez datoteke (kao JGitova za {@code GIT_CONFIG_NOSYSTEM}): ne čita se i ne sprema. */
    private static final class MemoryConfig extends FileBasedConfig {

        MemoryConfig(Config parent, FS fs) {
            super(parent, null, fs);
        }

        @Override
        public void load() {
            // ništa za čitati
        }

        @Override
        public void save() {
            // ostaje u memoriji
        }

        @Override
        public boolean isOutdated() {
            return false;
        }

        @Override
        public String toString() {
            return "MemoryConfig";
        }
    }
}
