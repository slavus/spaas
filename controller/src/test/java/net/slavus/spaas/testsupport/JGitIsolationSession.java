package net.slavus.spaas.testsupport;

import net.slavus.spaas.repo.JGitConfigIsolation;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/**
 * Testovi kao kontroler u produkciji ({@code InitCommand}): JGit bez git konfiguracije računala ({@code ~/.gitconfig},
 * {@code /etc/gitconfig}, {@code ~/.config/jgit/config}), pa ishod testa ne ovisi o tome radi li na razvojnom računalu
 * ili na CI runneru. Vrijedi za obične testove; Quarkus testovi imaju svoju kopiju JGita ({@link JGitIsolationStartup}).
 */
public class JGitIsolationSession implements LauncherSessionListener {

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        JGitConfigIsolation.install();
    }
}
