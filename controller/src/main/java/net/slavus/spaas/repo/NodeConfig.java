package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code nodes/<ime>.yml}. hostKey je u formatu {@code SHA256:...}. {@code profiles} su profili noda redom (uz
 * obavezni {@code base}), {@code extraPackages} dodatni paketi samo za taj node, a {@code hook} vlastita skripta noda
 * ispod {@code profiles/hooks/} (vidi {@code provision.ProfileStore#forNode}). {@code os} je distribucija noda
 * prepoznata pri dodavanju ({@code os: {id, version, family}}); null za nodeove dodane prije plana 4.
 *
 * <p>{@code origin} je {@value #ORIGIN_SPAAS} za node koji je pripremio spaas (čarobnjak, Task 6), a
 * {@value #ORIGIN_ADOPTED} ili null za preuzeti server (null: zapis iz vremena prije plana 4). {@code firewallAllow}
 * su dodatni dopušteni portovi ({@code port/tcp|udp} ili raspon {@code od-do/tcp|udp}) noda, npr. portovi postojećih
 * servisa iz revizije vatrozida preuzetog servera (Task 7). {@code firewallPolicy} ({@code deny|allow|deferred}, vidi
 * {@link #effectiveFirewallPolicy()}) kaže primjenjuje li skripta pripreme vatrozid.
 *
 * <p>{@code hw} ({@code cores, memMb, diskGb}) i {@code dockerVersion} zapisuju probe i priprema (zaglavlje i
 * kućište noda u GUI-ju). {@code updates} su postavke ažuriranja OS-a noda ({@link Updates}). {@code provisioning} je stanje pripreme čarobnjakom: {@value #PROVISIONING_RUNNING} dok
 * posao radi, {@value #PROVISIONING_FAILED} nakon greške (uz {@code provisioningStep}, korak od kojega
 * {@code POST /api/nodes/<n>/provision} nastavlja); null kad je node pripremljen ili nije pripreman čarobnjakom.
 *
 * <p>{@code backupSshKey} je javni SSH ključ backupa noda ({@code /etc/spaas/ssh/backup_ed25519.pub}) za SFTP cilj;
 * privatni ključ generira se na nodeu i ne napušta ga. Admin ga dodaje na SFTP poslužitelj (npr. Storage Box).
 *
 * <p>{@code schedulable} (zadano {@code true}, u yml se piše samo kao {@code false}) isključuje node iz preporuke
 * smještaja novih servisa (cordon, Task 14); postojeći servisi ostaju, a ručni odabir u čarobnjaku je i dalje moguć.
 *
 * <p>{@code scriptStale} je razlog zašto {@code bootstrap/<n>.sh} nije iscrtana nakon promjene ključeva klastera (stara
 * skripta ima stari blok ključeva); takva skripta ne ide na node dok je iscrtavanje ne makne
 * ({@code provision.StaleScript}).
 */
public record NodeConfig(
        String name,
        String address,
        int sshPort,
        String sshUser,
        String hostKey,
        String wgIp,
        Map<String, String> labels,
        List<String> profiles,
        Mode mode,
        String basePath,
        List<String> extraPackages,
        String hook,
        Os os,
        String origin,
        List<String> firewallAllow,
        Hw hw,
        String dockerVersion,
        String provisioning,
        String provisioningStep,
        String firewallPolicy,
        Updates updates,
        String backupSshKey,
        Boolean schedulable,
        String scriptStale,
        List<String> l4Allow,
        List<AcceptedItem> driftAccepted,
        String publicAddress) {

    /**
     * Javna adresa noda (IPv4 ili ime hosta) na kojoj ga drugi nodeovi dosežu. Za edge je to WireGuard endpoint ostalih
     * nodeova i adresa na koju trebaju pokazivati DNS zapisi; {@code address} je adresa za SSH iz kontrolera (na edgeu
     * instaliranom s install.sh {@code host.docker.internal}). Bez polja (klasteri prije plana 9) vrijedi
     * {@code address}.
     */
    public String publicEndpoint() {
        return publicAddress != null && !publicAddress.isBlank() ? publicAddress : address;
    }

    private static final java.util.regex.Pattern PUBLIC_ADDRESS = java.util.regex.Pattern.compile(
            "^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$");

    /**
     * Ispravna javna adresa: IPv4 ili ime hosta (bez porta i razmaka), ne {@code host.docker.internal}, {@code localhost}
     * ni {@code 127.x} (te vide samo kontroler ili sam node).
     */
    public static boolean isValidPublicAddress(String a) {
        if (a == null || !PUBLIC_ADDRESS.matcher(a).matches() || a.contains("..")) return false;
        String l = a.toLowerCase(java.util.Locale.ROOT);
        if (l.equals("host.docker.internal") || l.equals("localhost") || l.endsWith(".localhost")) return false;
        if (l.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            for (String part : l.split("\\.")) {
                if (Integer.parseInt(part) > 255) return false;
            }
            return !l.startsWith("127.") && !l.equals("0.0.0.0");
        }
        return !l.matches("[0-9.]+");
    }

    /** Bez {@code publicAddress}. */
    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates, String backupSshKey, Boolean schedulable, String scriptStale, List<String> l4Allow,
            List<AcceptedItem> driftAccepted) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                backupSshKey, schedulable, scriptStale, l4Allow, driftAccepted, null);
    }

    /**
     * Prihvaćeno odstupanje noda od profila (drift noda, {@code driftAccepted} u {@code nodes/<n>.yml}): stavka
     * {@code step}/{@code item} s vrijednošću {@code have} na nodeu nije odstupanje; promijeni li se {@code have}, opet
     * jest. Stavke sigurnosnih koraka (sshd, vatrozid, fail2ban, ključevi) se ne prihvaćaju.
     */
    public record AcceptedItem(String step, String item, String have, String acceptedBy, String at) {}

    /** Bez {@code driftAccepted}. */
    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates, String backupSshKey, Boolean schedulable, String scriptStale, List<String> l4Allow) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                backupSshKey, schedulable, scriptStale, l4Allow, null);
    }

    /**
     * Bez {@code l4Allow}: L4 portovi edgea ({@code port/tcp|udp}) koje vatrozidu dodaje kontroler (L4 rute kroz Caddy).
     * Odvojeni su od {@code firewallAllow} (portovi iz revizije i ručni), pa uklanjanje L4 rute zatvara samo svoj port.
     */
    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates, String backupSshKey, Boolean schedulable, String scriptStale) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                backupSshKey, schedulable, scriptStale, null);
    }

    public static final String ORIGIN_SPAAS = "spaas";
    public static final String ORIGIN_ADOPTED = "adopted";
    public static final String PROVISIONING_RUNNING = "running";
    public static final String PROVISIONING_FAILED = "failed";
    /** Vatrozid iz profila (deny); za node iz čarobnjaka zadano. */
    public static final String FIREWALL_DENY = "deny";
    /** Vatrozid bez odbijanja (politika allow). */
    public static final String FIREWALL_ALLOW = "allow";
    /** Vatrozid se još ne primjenjuje (preuzeti server prije potvrđene revizije); zadano za preuzeti server. */
    public static final String FIREWALL_DEFERRED = "deferred";

    public NodeConfig {
        if (origin != null && !origin.equals(ORIGIN_SPAAS) && !origin.equals(ORIGIN_ADOPTED)) {
            throw new IllegalArgumentException("origin mora biti spaas ili adopted: " + origin);
        }
        if (provisioning != null && !provisioning.equals(PROVISIONING_RUNNING)
                && !provisioning.equals(PROVISIONING_FAILED)) {
            throw new IllegalArgumentException("provisioning mora biti running ili failed: " + provisioning);
        }
        if (firewallPolicy != null && !firewallPolicy.equals(FIREWALL_DENY) && !firewallPolicy.equals(FIREWALL_ALLOW)
                && !firewallPolicy.equals(FIREWALL_DEFERRED)) {
            throw new IllegalArgumentException("firewallPolicy mora biti deny, allow ili deferred: " + firewallPolicy);
        }
        if (publicAddress != null && !isValidPublicAddress(publicAddress)) {
            throw new IllegalArgumentException("publicAddress mora biti IPv4 ili ime hosta: " + publicAddress);
        }
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates, String backupSshKey, Boolean schedulable) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                backupSshKey, schedulable, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates, String backupSshKey) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                backupSshKey, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy,
            Updates updates) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, updates,
                null);
    }

    /** Prima li node nove servise (zadano da); {@code schedulable} se u yml piše samo kad je {@code false}. */
    public boolean acceptsNewServices() {
        return !Boolean.FALSE.equals(schedulable);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep, String firewallPolicy) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, firewallPolicy, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow, Hw hw,
            String dockerVersion, String provisioning, String provisioningStep) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, hw, dockerVersion, provisioning, provisioningStep, null, null);
    }

    /**
     * Politika vatrozida noda: zapisana {@code firewallPolicy}, inače {@value #FIREWALL_DENY} za node iz čarobnjaka i
     * {@value #FIREWALL_DEFERRED} za preuzeti server (vatrozid tek nakon revizije i potvrde portova, Task 7).
     */
    public String effectiveFirewallPolicy() {
        if (firewallPolicy != null) return firewallPolicy;
        return provisionedBySpaas() ? FIREWALL_DENY : FIREWALL_DEFERRED;
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os, String origin, List<String> firewallAllow) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, origin, firewallAllow, null, null, null, null, null, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook, Os os) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                os, null, null);
    }

    /** Node koji je pripremio spaas (ne preuzeti server). */
    public boolean provisionedBySpaas() {
        return ORIGIN_SPAAS.equals(origin);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, null, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                null);
    }

    /**
     * Distribucija noda ({@code /etc/os-release}): {@code id} ({@code ID}), {@code version} ({@code VERSION_ID}) i
     * {@code family} ({@code rhel} ili {@code debian}), vidi {@code provision.Distro}.
     */
    public record Os(String id, String version, String family) {

        public static final List<String> FAMILIES = List.of("rhel", "debian");

        public Os {
            if (family != null && !FAMILIES.contains(family)) {
                throw new IllegalArgumentException("os.family mora biti rhel ili debian: " + family);
            }
        }
    }

    /**
     * Ažuriranja OS-a noda ({@code updates: {window}}): {@code window} je prozor za restart po politici
     * {@code window}, npr. {@code "Sun 03:00-05:00"} u UTC (vidi {@code osupdate.RebootPolicy.Window}). Format se
     * provjerava kad se politika koristi, da neispravan prozor ne sruši čitanje cijelog repoa.
     */
    public record Updates(String window) {}

    /** Hardver noda iz proba: broj jezgri, RAM u MB i veličina diska (datotečni sustav osnovne putanje) u GB. */
    public record Hw(Integer cores, Long memMb, Long diskGb) {}

    public enum Mode {
        SSH,
        AGENT;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
