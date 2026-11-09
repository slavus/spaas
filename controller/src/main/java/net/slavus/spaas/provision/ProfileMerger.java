package net.slavus.spaas.provision;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import net.slavus.spaas.provision.Profile.Fail2ban;
import net.slavus.spaas.provision.Profile.FileSpec;
import net.slavus.spaas.provision.Profile.Firewall;
import net.slavus.spaas.provision.Profile.Jail;
import net.slavus.spaas.provision.Profile.Packages;
import net.slavus.spaas.provision.Profile.Zram;

/**
 * Spajanje profila redom (spec 13): kasniji nadjačava ranije. Mape se spajaju duboko, popisi paketa,
 * {@code firewall.allow}, {@code fail2ban.ignoreip}, {@code hooks} i {@code basePathMountOptions} bez duplikata (redom
 * pojavljivanja), {@code files} po putanji, a skalari se nadjačavaju kad ih kasniji profil navodi.
 *
 * <p>Rezultat nema null popisa ni mapa (prazni su), ni null {@code packages}, {@code firewall} i {@code fail2ban};
 * skalari i {@code zram} su null kad ih nijedan profil ne navodi. Ime rezultata su imena profila spojena s {@code +}
 * (profili bez imena, npr. dodaci noda, se izostavljaju).
 */
public final class ProfileMerger {

    private ProfileMerger() {}

    public static Profile merge(List<Profile> profiles) {
        List<String> common = new ArrayList<>();
        List<String> rhel = new ArrayList<>();
        List<String> debian = new ArrayList<>();
        Map<String, Object> docker = new LinkedHashMap<>();
        Map<String, String> sshd = new LinkedHashMap<>();
        Map<String, String> sysctl = new LinkedHashMap<>();
        Map<String, String> journald = new LinkedHashMap<>();
        List<String> allow = new ArrayList<>();
        List<String> ignoreip = new ArrayList<>();
        List<String> hooks = new ArrayList<>();
        List<String> mountOptions = new ArrayList<>();
        Map<String, FileSpec> files = new LinkedHashMap<>();
        String policy = null;
        Jail jail = null;
        Boolean recidive = null;
        String backend = null;
        String autoUpdates = null;
        Zram zram = null;
        String timezone = null;
        String timeSync = null;
        String selinux = null;
        String rootShell = null;
        String thp = null;

        for (Profile p : profiles) {
            if (p.packages() != null) {
                union(common, p.packages().common());
                union(rhel, p.packages().rhel());
                union(debian, p.packages().debian());
            }
            if (p.dockerDaemon() != null) deepMerge(docker, p.dockerDaemon());
            putAllIgnoreCase(sshd, p.sshd());
            putAll(sysctl, p.sysctl());
            putAll(journald, p.journald());
            if (p.firewall() != null) {
                union(allow, p.firewall().allow());
                policy = or(p.firewall().policy(), policy);
            }
            if (p.fail2ban() != null) {
                jail = mergeJail(jail, p.fail2ban().sshd());
                recidive = or(p.fail2ban().recidive(), recidive);
                backend = or(p.fail2ban().backend(), backend);
                union(ignoreip, p.fail2ban().ignoreip());
            }
            if (p.files() != null) p.files().forEach(f -> files.put(f.path(), f));
            union(hooks, p.hooks());
            union(mountOptions, p.basePathMountOptions());
            autoUpdates = or(p.autoUpdates(), autoUpdates);
            zram = or(p.zram(), zram);
            timezone = or(p.timezone(), timezone);
            timeSync = or(p.timeSync(), timeSync);
            selinux = or(p.selinux(), selinux);
            rootShell = or(p.rootShell(), rootShell);
            thp = or(p.transparentHugepages(), thp);
        }

        String name = profiles.stream().map(Profile::name).filter(Objects::nonNull).collect(Collectors.joining("+"));
        return new Profile(name,
                new Packages(List.copyOf(common), List.copyOf(rhel), List.copyOf(debian)),
                Collections.unmodifiableMap(docker),
                Collections.unmodifiableMap(sshd),
                new Fail2ban(jail, recidive, List.copyOf(ignoreip), backend),
                new Firewall(List.copyOf(allow), policy),
                Collections.unmodifiableMap(sysctl),
                Collections.unmodifiableMap(journald),
                autoUpdates, zram, List.copyOf(files.values()), List.copyOf(hooks),
                null, timezone, timeSync, selinux, rootShell, thp, List.copyOf(mountOptions));
    }

    private static <T> T or(T later, T earlier) {
        return later != null ? later : earlier;
    }

    private static void union(List<String> into, Collection<String> more) {
        if (more == null) return;
        var seen = new LinkedHashSet<>(into);
        for (String s : more) {
            if (seen.add(s)) into.add(s);
        }
    }

    private static Jail mergeJail(Jail earlier, Jail later) {
        if (later == null) return earlier;
        if (earlier == null) return later;
        return new Jail(or(later.maxretry(), earlier.maxretry()), or(later.findtime(), earlier.findtime()),
                or(later.bantime(), earlier.bantime()), or(later.bantimeIncrement(), earlier.bantimeIncrement()),
                or(later.maxtime(), earlier.maxtime()));
    }

    /** sshd ključevi ne razlikuju velika i mala slova: kasnija vrijednost zamjenjuje raniju pod ranijim ključem. */
    private static void putAllIgnoreCase(Map<String, String> into, Map<String, String> more) {
        if (more == null) return;
        for (var e : more.entrySet()) {
            String key = into.keySet().stream().filter(k -> k.equalsIgnoreCase(e.getKey())).findFirst()
                    .orElse(e.getKey());
            into.put(key, e.getValue());
        }
    }

    private static void putAll(Map<String, String> into, Map<String, String> more) {
        if (more != null) into.putAll(more);
    }

    /** Kopira {@code more} u {@code into}; ugniježđene mape se spajaju, ostalo kasniji nadjačava. */
    @SuppressWarnings("unchecked")
    private static void deepMerge(Map<String, Object> into, Map<String, Object> more) {
        for (var e : more.entrySet()) {
            Object old = into.get(e.getKey());
            if (old instanceof Map<?, ?> oldMap && e.getValue() instanceof Map<?, ?> newMap) {
                Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) oldMap);
                deepMerge(merged, (Map<String, Object>) newMap);
                into.put(e.getKey(), Collections.unmodifiableMap(merged));
            } else if (e.getValue() instanceof Map<?, ?> newMap) {
                Map<String, Object> copy = new LinkedHashMap<>();
                deepMerge(copy, (Map<String, Object>) newMap);
                into.put(e.getKey(), Collections.unmodifiableMap(copy));
            } else {
                into.put(e.getKey(), e.getValue());
            }
        }
    }
}
