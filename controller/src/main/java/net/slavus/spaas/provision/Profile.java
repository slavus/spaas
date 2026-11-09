package net.slavus.spaas.provision;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Profil noda: YAML u {@code profiles/<ime>.yml} (spec 13). Profili se spajaju redom ({@link ProfileMerger}), a iz
 * rezultata se generira skripta pripreme {@code bootstrap/<node>.sh}. Ugrađeni profili ({@code base}, {@code tools},
 * {@code edge}, {@code db}, {@code small}) su klasni resursi {@code profiles/*.yml}; init ih upisuje u repo, a ako u
 * repou profila nema, koristi se ugrađeni ({@link ProfileStore}).
 *
 * <p>Shema (svi ključevi su neobavezni; nepoznat ključ je greška, vidi {@link ProfileStore#validate}):
 * <pre>
 * name: base                  # ako je naveden, mora biti jednak imenu datoteke
 * description: tekst za GUI  # jedan redak
 * packages:                   # paketi na hostu; skupovi se spajaju bez duplikata
 *   common: [curl]            # isto ime na obje obitelji
 *   rhel: [firewalld]         # samo RHEL obitelj (Rocky, Alma, RHEL)
 *   debian: [nftables]        # samo Debian obitelj (Debian, Ubuntu)
 * dockerDaemon: {...}         # /etc/docker/daemon.json; mape se spajaju duboko
 * sshd: {MaxAuthTries: "3"}   # drop-in /etc/ssh/sshd_config.d/00-spaas.conf; ključevi bez obzira na velika slova,
 *                             # Match, Include, AuthorizedKeysCommand(User), ForceCommand, Port i ListenAddress
 *                             # nisu dopušteni
 * fail2ban:
 *   backend: systemd
 *   sshd: {maxretry: 5, findtime: 10m, bantime: 1h, bantimeIncrement: true, maxtime: 1w}
 *   recidive: true
 *   ignoreip: [127.0.0.1/8, "{{wgSubnet}}", "{{adminIps}}"]   # IP ili CIDR; spajaju se bez duplikata
 * firewall:
 *   policy: deny              # deny | allow (ulazni promet koji nije u allow)
 *   allow: [22/tcp]           # port/protokol (tcp|udp); spajaju se bez duplikata
 * sysctl: {vm.swappiness: "10"}          # /etc/sysctl.d/90-spaas.conf
 * journald: {SystemMaxUse: 500M}          # drop-in [Journal] u /etc/systemd/journald.conf.d/
 * autoUpdates: security       # security (samo sigurnosna, bez restarta) | off
 * zram: {percent: 50}         # zram swap kao postotak RAM-a
 * timezone: UTC
 * timeSync: chrony            # usluga za sinkronizaciju vremena (chronyd na RHEL-u, chrony na Debianu)
 * selinux: enforcing          # enforcing | permissive (samo RHEL obitelj)
 * rootShell: fish             # shell interaktivne prijave roota, pokreće ga /root/.bashrc; login shell ostaje
 *                             # /bin/bash (naredbe kontrolera); paket mora biti u packages
 * transparentHugepages: never # always | madvise | never
 * basePathMountOptions: [noatime]  # opcije mounta basePath noda, ako je basePath zaseban mount
 * files:                      # datoteke koje skripta piše; putanja apsolutna ispod /etc, /usr/local ili /root
 *   - {path: /etc/x.conf, mode: "0644", content: "..."}   # mode je zadano 0644
 * hooks: [profiles/hooks/x.sh]          # skripte iz repoa koje se izvode na kraju koraka SYSTEM
 * </pre>
 *
 * <p>Vrijednosti u {@code files[].content} i {@code fail2ban.ignoreip} mogu sadržavati zamjenske oznake koje
 * generator skripte zamjenjuje vrijednostima noda: {@value #NODE} (ime noda), {@value #BASE_PATH} (basePath noda) i
 * {@value #WG_SUBNET} (WireGuard podmreža iz {@code cluster.yml}). Samo u {@code fail2ban.ignoreip} dopuštena je i
 * {@value #ADMIN_IPS} (cijeli popis {@code adminIps} iz {@code cluster.yml}, može biti prazan). Druge oznake
 * {@code {{...}}} nisu dopuštene.
 *
 * <p>Skalari ({@code autoUpdates}, {@code timezone}...), {@code zram} i polja {@code fail2ban.sshd} kasnijeg profila
 * nadjačavaju ranije; null znači "nije navedeno". Mape se spajaju po ključu ({@code sshd} bez obzira na velika
 * slova), a popisi bez duplikata ({@code files} po putanji).
 */
public record Profile(
        String name,
        Packages packages,
        Map<String, Object> dockerDaemon,
        Map<String, String> sshd,
        Fail2ban fail2ban,
        Firewall firewall,
        Map<String, String> sysctl,
        Map<String, String> journald,
        String autoUpdates,
        Zram zram,
        List<FileSpec> files,
        List<String> hooks,
        String description,
        String timezone,
        String timeSync,
        String selinux,
        String rootShell,
        String transparentHugepages,
        List<String> basePathMountOptions) {

    public static final String NODE = "{{node}}";
    public static final String BASE_PATH = "{{basePath}}";
    public static final String WG_SUBNET = "{{wgSubnet}}";
    public static final String ADMIN_IPS = "{{adminIps}}";

    /** Isti profil s drugim imenom (ime je ime datoteke). */
    public Profile withName(String newName) {
        return new Profile(newName, packages, dockerDaemon, sshd, fail2ban, firewall, sysctl, journald, autoUpdates,
                zram, files, hooks, description, timezone, timeSync, selinux, rootShell, transparentHugepages,
                basePathMountOptions);
    }

    /** Paketi na hostu: zajednički i po obitelji distribucije. */
    public record Packages(List<String> common, List<String> rhel, List<String> debian) {

        /** Zajednički paketi pa paketi obitelji, redom. */
        public List<String> forFamily(Distro.Family family) {
            List<String> all = new ArrayList<>(common == null ? List.of() : common);
            List<String> own = family == Distro.Family.RHEL ? rhel : debian;
            if (own != null) all.addAll(own);
            return List.copyOf(all);
        }
    }

    /** {@code policy} je {@code deny} ili {@code allow}; {@code allow} su unosi {@code port/protokol}. */
    public record Firewall(List<String> allow, String policy) {}

    /** {@code recidive} je null kad profil ne navodi vrijednost (ne nadjačava raniji profil). */
    public record Fail2ban(Jail sshd, Boolean recidive, List<String> ignoreip, String backend) {}

    /**
     * Jail {@code sshd}; vremena su u fail2ban zapisu ({@code 10m}, {@code 1h}, {@code 1w}). Polje null znači "nije
     * navedeno" (spaja se polje po polje).
     */
    public record Jail(Integer maxretry, String findtime, String bantime, Boolean bantimeIncrement, String maxtime) {}

    public record Zram(int percent) {}

    /** Datoteka na nodeu; {@code mode} je oktalni zapis (zadano {@code 0644}). */
    public record FileSpec(String path, String mode, String content) {

        public static final String DEFAULT_MODE = "0644";

        public FileSpec {
            if (mode == null) mode = DEFAULT_MODE;
        }
    }
}
