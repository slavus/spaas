package net.slavus.spaas.api.dto;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Dodavanje noda ({@code POST /api/nodes}). Dva načina ({@code mode}):
 * <ul>
 *   <li>{@value #MODE_EXISTING} (zadano, i kad {@code mode} nije naveden): node je već pripremljen i ključ
 *       {@code spaas-control} je na njemu (preuzimanje postojećeg servera, dev stack). Samo se provjeri veza i
 *       commita {@code nodes/<n>.yml} bez {@code origin}; instalacija {@code spaas-node} ide u posao.</li>
 *   <li>{@value #MODE_PROVISION}: čarobnjak za novi node (spec 13). Posao pripreme s koracima; {@code password} je
 *       jednokratna lozinka za {@code root} (izostavljena: ključ je već na nodeu), {@code profiles},
 *       {@code extraPackages} i {@code hook} idu u {@code nodes/<n>.yml}, a node dobiva {@code origin: spaas}.</li>
 * </ul>
 * {@code nodeMode} je način rada noda ({@value #NODE_MODE_SSH}, zadano, ili {@value #NODE_MODE_AGENT}: metrike i
 * događaji stižu uživo preko wg0, naredbe i dalje idu SSH-om); agent način je samo za čarobnjak (postojeći node ga
 * dobiva naknadno, kad ima wg IP: {@code PUT /api/nodes/<n>/mode}).
 * Lozinka vrijedi samo za ovaj zahtjev: nikad se ne sprema ni logira, {@link #toString()} je ne prikazuje, a posao je
 * briše ({@link #clearPassword()}) odmah nakon prvog koraka.
 */
public record AddNodeRequest(String name, String address, Integer port, String user, String hostKey,
        String basePath, Map<String, String> labels, String mode, char[] password, List<String> profiles,
        List<String> extraPackages, String hook, String nodeMode) {

    public static final String NODE_MODE_SSH = "ssh";
    public static final String NODE_MODE_AGENT = "agent";

    public static final String MODE_EXISTING = "existing";
    public static final String MODE_PROVISION = "provision";

    public AddNodeRequest(String name, String address, Integer port, String user, String hostKey, String basePath,
            Map<String, String> labels) {
        this(name, address, port, user, hostKey, basePath, labels, null, null, null, null, null, null);
    }

    /** Bez načina rada noda (SSH). */
    public AddNodeRequest(String name, String address, Integer port, String user, String hostKey, String basePath,
            Map<String, String> labels, String mode, char[] password, List<String> profiles,
            List<String> extraPackages, String hook) {
        this(name, address, port, user, hostKey, basePath, labels, mode, password, profiles, extraPackages, hook, null);
    }

    /** Je li traženi način rada agent; {@code null} i {@value #NODE_MODE_SSH} su SSH. */
    public boolean agentMode() {
        if (nodeMode == null || nodeMode.equals(NODE_MODE_SSH)) return false;
        if (nodeMode.equals(NODE_MODE_AGENT)) return true;
        throw new IllegalArgumentException("nodeMode mora biti " + NODE_MODE_SSH + " ili " + NODE_MODE_AGENT + ": "
                + nodeMode.replaceAll("[^A-Za-z0-9_-]", ""));
    }

    /** Čarobnjak za novi node; inače postojeći (već pripremljen) node. */
    public boolean provision() {
        if (mode == null || mode.equals(MODE_EXISTING)) return false;
        if (mode.equals(MODE_PROVISION)) return true;
        throw new IllegalArgumentException("mode mora biti " + MODE_PROVISION + " ili " + MODE_EXISTING + ": "
                + mode.replaceAll("[^A-Za-z0-9_-]", ""));
    }

    public boolean hasPassword() {
        return password != null && password.length > 0;
    }

    /** Briše lozinku iz memorije (isti niz koji je stigao u zahtjevu). */
    public void clearPassword() {
        if (password != null) Arrays.fill(password, '\0');
    }

    @Override
    public String toString() {
        return "AddNodeRequest[name=" + name + ", address=" + address + ", port=" + port + ", user=" + user
                + ", hostKey=" + hostKey + ", basePath=" + basePath + ", labels=" + labels + ", mode=" + mode
                + ", password=" + (password == null ? "null" : "***") + ", profiles=" + profiles
                + ", extraPackages=" + extraPackages + ", hook=" + hook + ", nodeMode=" + nodeMode + "]";
    }
}
