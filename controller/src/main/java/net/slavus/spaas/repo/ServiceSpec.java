package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public record ServiceSpec(
        String name,
        String node,
        Map<String, String> labels,
        String domain,
        Expose expose,
        Integer hostPort,
        Backup backup,
        List<String> admins,
        Adoption adoption,
        List<L4> l4,
        Boolean internal) {

    /** Servis bez oznake {@code internal} (null = ne). */
    public ServiceSpec(String name, String node, Map<String, String> labels, String domain, Expose expose,
            Integer hostPort, Backup backup, List<String> admins, Adoption adoption, List<L4> l4) {
        this(name, node, labels, domain, expose, hostPort, backup, admins, adoption, l4, null);
    }

    /** Servis bez preuzimanja (adoption == null), kao do plana 2. */
    public ServiceSpec(String name, String node, Map<String, String> labels, String domain, Expose expose,
            Integer hostPort, Backup backup, List<String> admins) {
        this(name, node, labels, domain, expose, hostPort, backup, admins, null, null);
    }

    /** Servis bez L4 ruta ({@code l4 == null}). */
    public ServiceSpec(String name, String node, Map<String, String> labels, String domain, Expose expose,
            Integer hostPort, Backup backup, List<String> admins, Adoption adoption) {
        this(name, node, labels, domain, expose, hostPort, backup, admins, adoption, null);
    }

    /** Isti servis s drugim L4 rutama (null ili prazno: bez). */
    public ServiceSpec withL4(List<L4> entries) {
        return new ServiceSpec(name, node, labels, domain, expose, hostPort, backup, admins, adoption,
                entries == null || entries.isEmpty() ? null : List.copyOf(entries), internal);
    }

    /** Isti servis s oznakom {@code internal} (false i null: bez oznake). */
    public ServiceSpec withInternal(boolean on) {
        return new ServiceSpec(name, node, labels, domain, expose, hostPort, backup, admins, adoption, l4,
                on ? Boolean.TRUE : null);
    }

    /**
     * Interni servis ({@code app.yml internal: true}): izloženi kontejner je dostupan samo unutar klastera, na wg IP-u
     * noda (ne-edge node) ili na mreži {@code edge} (edge node), bez domene, Caddy rute i javnog porta. Služi npr.
     * ugrađenom openldapu, do kojeg kontroler mora doći.
     */
    @JsonIgnore
    public boolean internalOnly() {
        return Boolean.TRUE.equals(internal);
    }

    /** L4 rute servisa; nikad null. */
    @JsonIgnore
    public List<L4> l4Entries() {
        return l4 == null ? List.of() : l4;
    }

    /**
     * L4 ruta servisa ({@code app.yml l4:}): Caddy na edgeu sluša {@code port}/{@code protocol} ({@code tcp|udp}) i
     * prosljeđuje do {@code container}:{@code containerPort}. {@code tls}: {@code none} (čisti TCP/UDP),
     * {@code terminate} (Caddy drži certifikat za {@code sni} i prosljeđuje dešifrirano, npr. LDAPS 636 → LDAP 389)
     * ili {@code passthrough} (usmjeravanje po {@code sni} bez dešifriranja). {@code hostPort} dodjeljuje kontroler
     * za servis na ne-edge nodeu ({@code <wgIp>:<hostPort>:<containerPort>}, kao HTTP expose); na edgeu je null.
     */
    public record L4(int port, String protocol, String container, int containerPort, String tls, String sni,
            Integer hostPort) {

        /** Ista ruta s drugim host portom. */
        public L4 withHostPort(Integer p) {
            return new L4(port, protocol, container, containerPort, tls, sni, p);
        }
    }

    /** Usklađen (kontroler ga u cijelosti vodi) ili nikad preuzet servis. */
    @JsonIgnore
    public boolean isManaged() {
        return adoption == null || adoption.state() == Adoption.State.MANAGED;
    }

    /**
     * Servis s rutom u Caddyju (ako ima domenu): usklađen ili u usklađivanju ({@code converting} već ima
     * {@code compose.yml} u repou i pokreće se kao projekt {@code <svc>}).
     */
    @JsonIgnore
    public boolean isRouted() {
        return isManaged() || adoption.state() == Adoption.State.CONVERTING;
    }

    /**
     * Preuzeti servis: izvorni compose datoteke ostaju u {@code sourceDir} na nodeu, a u repou su kopije u
     * {@code services/<svc>/source/}. {@code originalPorts} su {@code ports} zapisi prije usklađivanja.
     */
    public record Adoption(
            State state,
            String sourceDir,
            String project,
            List<String> composeFiles,
            List<String> originalPorts) {

        public enum State {
            UNMANAGED,
            CONVERTING,
            MANAGED;

            @JsonValue
            public String yamlValue() {
                return name().toLowerCase(Locale.ROOT);
            }
        }
    }

    public record Expose(String container, int port) {}

    public record Backup(
            String mode,
            String schedule,
            Keep keep,
            String verify,
            List<String> pre,
            List<String> post) {}

    public record Keep(int local, int daily, int weekly, int monthly) {}
}
