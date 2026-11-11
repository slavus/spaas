package net.slavus.spaas.ldap;

import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.rbac.LdapSettings;

/**
 * Adresa LDAP-a za kontroler. Uz {@code ldap.service} to je interni servis klastera ({@code internal: true}) na edge
 * nodeu, gdje radi i kontroler: {@code ldap://<svc>-<kontejner>-1:<port>} preko zasebne mreže
 * {@value ComposeValidator#LDAP_NETWORK} (samo kontroler i taj kontejner). Servis na drugom nodeu nije dopušten
 * (nešifrirani LDAP ne ide kroz mrežu), pa se tada koristi {@code ldaps://} ili StartTLS. Inače {@code ldap.url}.
 */
public final class LdapEndpoint {

    private LdapEndpoint() {}

    /**
     * @throws LdapUnavailableException interni servis ne postoji, nije {@code internal: true}, kontejner ili port ne
     *     odgovaraju njegovom {@code expose}, nije na edge nodeu ili još nije na mreži spaas-ldap
     */
    public static String resolve(LdapSettings s, ClusterState state) throws LdapUnavailableException {
        if (s.service() == null) {
            return s.url();
        }
        checkTarget(s, state);
        LdapSettings.InternalLdap in = s.service();
        byte[] compose = state.compose(in.service());
        boolean joined;
        try {
            joined = compose != null && ComposeFile.parse(compose).networks(in.container())
                    .contains(ComposeValidator.LDAP_NETWORK);
        } catch (RuntimeException e) {
            joined = false;
        }
        if (!joined) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " još nije na mreži "
                    + ComposeValidator.LDAP_NETWORK + " (posao premještanja još traje ili nije uspio; spremi LDAP postavke ponovno ili primijeni servis)");
        }
        return "ldap://" + in.service() + "-" + in.container() + "-1:" + in.port();
    }

    /**
     * Smije li {@code ldap.service} pokazivati na servis (postoji, {@code internal: true}, isti kontejner i port, na
     * edge nodeu); mreža spaas-ldap se dodaje tek kad se servis ponovno spremi.
     */
    public static void checkTarget(LdapSettings s, ClusterState state) throws LdapUnavailableException {
        LdapSettings.InternalLdap in = s.service();
        if (in == null) {
            return;
        }
        ServiceSpec spec = state.services().get(in.service());
        if (spec == null) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " ne postoji");
        }
        if (!spec.internalOnly() || spec.expose() == null) {
            // nešifrirani ldap:// je dopušten samo prema servisu koji je dostupan isključivo kontroleru
            throw new LdapUnavailableException("Servis " + in.service() + " nije interni servis (internal: true s"
                    + " expose), pa ne može biti LDAP klastera");
        }
        if (!spec.expose().container().equals(in.container()) || spec.expose().port() != in.port()) {
            throw new LdapUnavailableException("ldap.service (" + in.container() + ":" + in.port() + ") ne odgovara"
                    + " izloženom kontejneru servisa " + in.service() + " (" + spec.expose().container() + ":"
                    + spec.expose().port() + ")");
        }
        if (spec.node() == null || !spec.node().equals(state.cluster().edgeNode())) {
            throw new LdapUnavailableException("Interni LDAP servis " + in.service() + " mora biti na edge nodeu ("
                    + state.cluster().edgeNode() + "); za LDAP na drugom nodeu koristi ldaps:// ili StartTLS");
        }
    }
    /** Postavke s razriješenom adresom ({@code url}). */
    public static LdapSettings withUrl(LdapSettings s, String url) {
        return new LdapSettings(s.enabled(), url, s.startTls(), s.bindDn(), s.userBase(), s.userFilter(), s.uidAttr(),
                s.mailAttr(), s.nameAttr(), s.groupBase(), s.memberAttr(), s.syncMinutes(), s.caCertPem(), s.service(),
                s.groups());
    }
}
