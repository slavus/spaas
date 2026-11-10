package net.slavus.spaas.compose;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Polja kontejnera kojima compose dobiva pristup hostu ili drugim kontejnerima mimo pravila spec 7: dijeljeni
 * {@code network_mode}, {@code pid}, {@code ipc}, {@code uts}, {@code userns_mode}, {@code volumes_from},
 * {@code privileged} i {@code devices}. Ista lista vrijedi za kopiju tjedne provjere vraćanja ({@code VerifyIsolation})
 * i, uz {@link #withPrivileges} ({@code cap_add}, {@code security_opt} osim {@code no-new-privileges}), za predloške
 * iz vanjskog kataloga, koje admin nije sam napisao. Bind mountovi izvan {@code ./_data/} odbija već
 * {@link ComposeValidator} ({@code VOLUME_NOT_UNDER_DATA}).
 */
public final class HostAccess {

    /** {@code security_opt} koji samo pooštrava kontejner. */
    private static final Set<String> HARDENING = Set.of("no-new-privileges", "no-new-privileges:true",
            "no-new-privileges=true");

    private HostAccess() {}

    /** Opisi problema kontejnera {@code k} (npr. {@code "privileged: true"}), bez imena kontejnera. */
    public static List<String> problems(ComposeFile c, String k) {
        List<String> out = new ArrayList<>();
        String nm = c.field(k, "network_mode");
        if (nm != null && (nm.equals("host") || nm.startsWith("container:"))) {
            out.add("network_mode: " + nm);
        }
        for (String key : List.of("pid", "ipc", "uts", "userns_mode")) {
            String v = c.field(k, key);
            if (v != null && (v.equals("host") || v.startsWith("container:"))) {
                out.add(key + ": " + v);
            }
        }
        if (c.field(k, "volumes_from") != null) {
            out.add("volumes_from");
        }
        if (isTrue(c.field(k, "privileged"))) {
            out.add("privileged: true");
        }
        if (c.field(k, "devices") != null) {
            out.add("devices");
        }
        return out;
    }

    /** {@link #problems} uz dodatne ovlasti kernela: {@code cap_add} i {@code security_opt} (osim pooštravanja). */
    public static List<String> withPrivileges(ComposeFile c, String k) {
        List<String> out = new ArrayList<>(problems(c, k));
        if (c.field(k, "cap_add") != null) {
            out.add("cap_add: " + c.field(k, "cap_add"));
        }
        Object opts = c.raw(k, "security_opt");
        if (opts != null) {
            List<?> list = opts instanceof List<?> l ? l : List.of(opts);
            for (Object o : list) {
                String s = String.valueOf(o).strip();
                if (!HARDENING.contains(s)) out.add("security_opt: " + s);
            }
        }
        if (c.raw(k, "cgroup") instanceof String s && s.equals("host")) {
            out.add("cgroup: host");
        }
        return out;
    }

    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && "true".equalsIgnoreCase(v.toString());
    }
}
