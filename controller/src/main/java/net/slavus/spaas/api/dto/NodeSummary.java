package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.osupdate.OsUpdateStatus;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Node za popis i zaglavlje noda u GUI-ju. {@code memTotalMb} i {@code memAvailableMb} su iz {@code /proc/meminfo}
 * (keš 5 min); null kad node nije dostupan. Ostalo je iz {@code nodes/<n>.yml} ({@code hw}, {@code os},
 * {@code dockerVersion} zapisuju probe i priprema; {@code updateWindow} je {@code updates.window}) i iz baze
 * kontrolera: {@code profileState} je stanje zadnje provjere profila ({@code in-sync|drift|script-pending|unknown}),
 * {@code updates} zadnja provjera ažuriranja OS-a (null dok je nije bilo). {@code schedulable} je false za node koji
 * ne prima nove servise (cordon). {@code busy} je opis operacije koja trenutno drži node ({@code node.NodeOps}, npr.
 * "restart noda"), null kad je node slobodan. {@code mode} je način rada noda ({@code ssh|agent}), a
 * {@code agentLastPush} zadnji primljeni push agenta (ISO-8601, od pokretanja kontrolera), null bez njega. Popis nikad
 * ne čeka SSH.
 */
public record NodeSummary(String name, String address, boolean edge, String basePath, List<String> services,
        Long memTotalMb, Long memAvailableMb, int sshPort, String sshUser, String wgIp, Map<String, String> labels,
        List<String> profiles, List<String> extraPackages, String hook, NodeConfig.Os os, NodeConfig.Hw hw,
        String dockerVersion, String origin, String provisioning, String provisioningStep, String updateWindow,
        String backupSshKey, String profileState, Updates updates, boolean schedulable, String busy, String mode,
        String agentLastPush) {

    public NodeSummary(String name, String address, boolean edge, String basePath, List<String> services,
            Long memTotalMb, Long memAvailableMb) {
        this(name, address, edge, basePath, services, memTotalMb, memAvailableMb, 22, "root", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, true, null, "ssh", null);
    }

    /** Polja iz {@code nodes/<n>.yml}; stanje iz baze dodaje {@link #withStatus}. */
    public static NodeSummary of(String name, NodeConfig n, boolean edge, List<String> services, Long memTotalMb,
            Long memAvailableMb) {
        return new NodeSummary(name, n.address(), edge, n.basePath(), services, memTotalMb, memAvailableMb,
                n.sshPort(), n.sshUser(), n.wgIp(), n.labels(), n.profiles(), n.extraPackages(), n.hook(), n.os(),
                n.hw(), n.dockerVersion(), n.origin(), n.provisioning(), n.provisioningStep(),
                n.updates() == null ? null : n.updates().window(), n.backupSshKey(), null, null,
                n.acceptsNewServices(), null, n.mode() == null ? "ssh" : n.mode().yamlValue(), null);
    }

    /** Sažetak zadnje provjere ažuriranja OS-a za popis nodeova. */
    public record Updates(int available, int security, boolean rebootRequired, String checkedAt) {

        public static Updates of(OsUpdateStatus s) {
            if (s == null) return null;
            return new Updates(s.available(), s.security(), s.rebootRequired(),
                    s.checkedAt() == null ? null : s.checkedAt().toString());
        }
    }

    /** Isti node uz stanje kontrolera (profil, ažuriranja, operacija koja drži node). */
    public NodeSummary withStatus(String profileState, Updates updates, String busy) {
        return new NodeSummary(name, address, edge, basePath, services, memTotalMb, memAvailableMb, sshPort, sshUser,
                wgIp, labels, profiles, extraPackages, hook, os, hw, dockerVersion, origin, provisioning,
                provisioningStep, updateWindow, backupSshKey, profileState, updates, schedulable, busy, mode,
                agentLastPush);
    }

    /** Isti node uz zadnji push agenta (ISO-8601) ili null. */
    public NodeSummary withAgentLastPush(String at) {
        return new NodeSummary(name, address, edge, basePath, services, memTotalMb, memAvailableMb, sshPort, sshUser,
                wgIp, labels, profiles, extraPackages, hook, os, hw, dockerVersion, origin, provisioning,
                provisioningStep, updateWindow, backupSshKey, profileState, updates, schedulable, busy, mode, at);
    }
}
