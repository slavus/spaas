package net.slavus.spaas.ldap;

import net.slavus.spaas.caddy.Upstreams;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.rbac.LdapSettings;

/**
 * Adresa LDAP-a za kontroler. Uz {@code ldap.service} to je interni servis klastera ({@code internal: true}): na
 * edge nodeu {@code ldap://<svc>-<kontejner>-1:<port>} preko mreže {@code edge}, a na drugom nodeu
 * {@code ldap://<wgIp>:<hostPort>} kroz WireGuard ({@link Upstreams#of}). Inače {@code ldap.url}.
 */
public final class LdapEndpoint {

    private LdapEndpoint() {}

    /**
     * @throws LdapUnavailableException interni servis ne postoji, nije {@code internal: true}, kontejner ili port ne
     *     odgovaraju njegovom {@code expose}, ili još nema adresu (node bez wg IP-a, servis bez host porta)
     */
    public static String resolve(LdapSettings s, ClusterState state) throws LdapUnavailableException {
        if (s.service() == null) {
            return s.url();
        }
        LdapSettings.InternalLdap in = s.service();
        ServiceSpec spec = state.services().get(in.service());
        if (spec == null) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " ne postoji");
        }
        if (!spec.internalOnly() || spec.expose() == null) {
            // nešifrirani ldap:// je dopušten samo prema servisu koji je dostupan isključivo unutar klastera
            throw new LdapUnavailableException("Servis " + in.service() + " nije interni servis (internal: true s"
                    + " expose), pa ne može biti LDAP klastera");
        }
        if (!spec.expose().container().equals(in.container()) || spec.expose().port() != in.port()) {
            throw new LdapUnavailableException("ldap.service (" + in.container() + ":" + in.port() + ") ne odgovara"
                    + " izloženom kontejneru servisa " + in.service() + " (" + spec.expose().container() + ":"
                    + spec.expose().port() + ")");
        }
        NodeConfig node = spec.node() == null ? null : state.nodes().get(spec.node());
        if (node == null) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " nije smješten na node");
        }
        boolean edge = node.name().equals(state.cluster().edgeNode())
                || state.cluster().network() == net.slavus.spaas.repo.ClusterConfig.Network.SWARM;
        if (!edge && (node.wgIp() == null || spec.hostPort() == null)) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " još nema adresu na wg mreži");
        }
        return "ldap://" + Upstreams.of(spec, state.cluster(), node);
    }

    /** Postavke s razriješenom adresom ({@code url}). */
    public static LdapSettings withUrl(LdapSettings s, String url) {
        return new LdapSettings(s.enabled(), url, s.startTls(), s.bindDn(), s.userBase(), s.userFilter(), s.uidAttr(),
                s.mailAttr(), s.nameAttr(), s.groupBase(), s.memberAttr(), s.syncMinutes(), s.caCertPem(), s.service(),
                s.groups());
    }
}
