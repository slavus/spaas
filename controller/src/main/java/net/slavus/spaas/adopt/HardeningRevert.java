package net.slavus.spaas.adopt;

import static net.slavus.spaas.adopt.HardeningSteps.TIMEOUT;
import static net.slavus.spaas.adopt.HardeningSteps.WORD;
import static net.slavus.spaas.adopt.HardeningSteps.must;
import static net.slavus.spaas.adopt.HardeningSteps.quiet;

import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.adopt.HardeningSteps.Run;
import net.slavus.spaas.adopt.NodeHardening.Step;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.provision.SshdHardening;

/**
 * Povratak koraka ojačavanja iz kopije na nodeu ({@link AdoptBackup}), kroz postojeću sesiju: datoteke na stanje prije
 * koraka i usluge kakve su bile ({@code meta} u manifestu). Prije svakog reloada firewalld-a provjerava se da runtime
 * i permanent stanje nisu razišli ({@link FirewalldConsistency}). Ključevi vraćaju samo blok spaas.
 */
final class HardeningRevert {

    static final String DELETE_AUDIT_TABLE =
            "if nft list table inet spaas_audit >/dev/null 2>&1; then nft delete table inet spaas_audit; fi";
    static final String DELETE_SPAAS_TABLE =
            "if nft list table inet spaas >/dev/null 2>&1; then nft delete table inet spaas; fi";

    private final HardeningSteps steps;

    HardeningRevert(HardeningSteps steps) {
        this.steps = steps;
    }

    /**
     * @param data podaci koraka (ključevi: retci premješteni iz starog bloka)
     * @param rollback povratak odmah nakon neuspjele promjene u istom poslu (repo tada još nije mijenjan)
     */
    void actions(Run run, NodeExecutor ex, Step step, String backup, String data, boolean rollback) {
        switch (step) {
            case KEYS -> keys(run, ex, backup, data, rollback);
            case FAIL2BAN -> {
                AdoptBackup.Manifest m = AdoptBackup.restore(ex, backup, run.job::log);
                boolean active = "active".equals(m.meta("active"));
                boolean enabled = "enabled".equals(m.meta("enabled"));
                if (active) {
                    quiet(ex, "systemctl reload fail2ban");
                } else if (enabled) {
                    quiet(ex, "systemctl stop fail2ban");
                } else {
                    quiet(ex, "systemctl disable --now fail2ban");
                }
                if ("no".equals(m.meta("installed"))) run.job.log("paket fail2ban ostaje instaliran (zaustavljen)");
            }
            case FIREWALL_AUDIT -> {
                AdoptBackup.Manifest m = AdoptBackup.read(ex, backup);
                if ("firewalld".equals(m.meta("mode"))) {
                    String old = m.meta("logDenied");
                    if (old == null || !WORD.matcher(old).matches()) {
                        throw new IllegalStateException("Kopija " + backup + " nema ispravan LogDenied");
                    }
                    FirewalldConsistency.require(ex, "Povratak revizije (--set-log-denied)");
                    AdoptBackup.restore(ex, backup, run.job::log);
                    must(ex, "firewall-cmd --set-log-denied=" + old, TIMEOUT);
                } else {
                    AdoptBackup.restore(ex, backup, run.job::log);
                    if ("nft".equals(m.meta("mode"))) must(ex, DELETE_AUDIT_TABLE, TIMEOUT);
                }
            }
            case FIREWALL_DENY -> {
                firewall(run, ex, backup);
                if (!rollback) {
                    steps.commitDeferred(run.name, run.user, "nodeovi: vatrozid preuzetog servera " + run.name
                            + " vraćen (deny povučen, politika odgođena)");
                }
            }
            case PASSWORD_OFF -> {
                AdoptBackup.restore(ex, backup, run.job::log);
                must(ex, "sshd -t", TIMEOUT);
                must(ex, SshdHardening.RELOAD, TIMEOUT);
                if (!rollback) steps.newSession(run);
            }
            case PROFILE -> {
                AdoptBackup.Manifest m = AdoptBackup.restore(ex, backup, run.job::log);
                must(ex, "sshd -t", TIMEOUT);
                must(ex, SshdHardening.RELOAD, TIMEOUT);
                quiet(ex, "systemctl daemon-reload");
                quiet(ex, "active".equals(m.meta("fail2ban")) ? "systemctl reload fail2ban"
                        : "systemctl disable --now fail2ban");
                if ("active".equals(m.meta("docker"))) quiet(ex, "systemctl reload docker");
                quiet(ex, "sysctl --system");
                quiet(ex, "systemctl restart systemd-journald");
                run.job.log("paketi, ljuska roota, hookovi i SELinux oznake ostaju; promjene daemon.json koje traže "
                        + "restart Dockera vrijede tek nakon ručnog restarta, a način SELinuxa nakon ponovnog "
                        + "pokretanja");
                if (!rollback) steps.newSession(run);
            }
        }
    }

    /**
     * Samo blok spaas: blok iz kopije (ili ništa ako ga nije bilo) zamjenjuje sadašnji, a ostale linije (i ključevi
     * dodani nakon koraka) ostaju. Nakon upisa (osim pri povratku odmah nakon neuspjele promjene) nova SSH sesija; ako
     * ne uspije, vraća se sadržaj prije povratka.
     */
    private void keys(Run run, NodeExecutor ex, String backup, String data, boolean rollback) {
        String original = AdoptBackup.copy(ex, backup, AuthorizedKeysBlock.PATH)
                .map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
        Optional<byte[]> now = ex.read(AuthorizedKeysBlock.PATH);
        if (now.isEmpty()) {
            run.job.log(AuthorizedKeysBlock.PATH + " ne postoji; nema bloka za povratak");
            return;
        }
        String current = new String(now.get(), StandardCharsets.UTF_8);
        List<String> kept = data == null ? List.of() : HardeningSteps.fromJson(data, new TypeReference<>() {});
        String reverted = AuthorizedKeysBlock.revert(current, original, kept);
        if (reverted.equals(current)) {
            run.job.log("blok spaas je već kakav je bio prije koraka");
            return;
        }
        ex.write(AuthorizedKeysBlock.PATH, reverted.getBytes(StandardCharsets.UTF_8), "600");
        if (rollback) return; // nova sesija upravo nije uspjela; vraća se kroz staru
        try {
            steps.newSession(run);
        } catch (RuntimeException e) {
            ex.write(AuthorizedKeysBlock.PATH, now.get(), "600");
            throw new IllegalStateException(HardeningSteps.message(e) + "; " + AuthorizedKeysBlock.PATH
                    + " je vraćen na stanje prije povratka", e);
        }
        run.job.log("blok spaas vraćen iz " + backup + "; ostale linije nepromijenjene");
    }

    /**
     * Vatrozid na stanje prije koraka deny. Redom: provjera firewalld-a (ako će biti reload), isključivanje jedinice
     * spaas-firewall (prije vraćanja datoteka, dok jedinica još postoji), brisanje ili ponovno učitavanje tablice
     * {@code inet spaas}, datoteke iz kopije, pa firewalld (zadana zona i reload, ili zaustavljanje).
     */
    private static void firewall(Run run, NodeExecutor ex, String backup) {
        AdoptBackup.Manifest m = AdoptBackup.read(ex, backup);
        String firewalld = m.meta("firewalldActive");
        if ("active".equals(firewalld)) FirewalldConsistency.require(ex, "Povratak vatrozida (firewall-cmd --reload)");
        if (!"enabled".equals(m.meta("unitEnabled"))) quiet(ex, "systemctl disable spaas-firewall.service");
        boolean tableBefore = "present".equals(m.meta("spaasTable"));
        if (!tableBefore) must(ex, DELETE_SPAAS_TABLE, TIMEOUT);
        AdoptBackup.restore(ex, backup, run.job::log);
        if (tableBefore) must(ex, "nft -f " + HardeningSteps.FIREWALL_FILES.get(0), TIMEOUT);
        must(ex, "systemctl daemon-reload", TIMEOUT);
        if (firewalld == null) return;
        if ("active".equals(firewalld)) {
            String zone = m.meta("defaultZone");
            if (zone != null && WORD.matcher(zone).matches() && !zone.equals("unknown")) {
                must(ex, "firewall-cmd --set-default-zone=" + zone, TIMEOUT);
            }
            must(ex, "firewall-cmd --reload", TIMEOUT);
        } else if ("enabled".equals(m.meta("firewalldEnabled"))) {
            quiet(ex, "systemctl stop firewalld");
        } else {
            quiet(ex, "systemctl disable --now firewalld");
        }
    }
}
