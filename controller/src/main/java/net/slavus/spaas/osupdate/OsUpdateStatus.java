package net.slavus.spaas.osupdate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stanje ažuriranja OS-a noda (spec 13): broj dostupnih i sigurnosnih ažuriranja, treba li restart, kernel, zadnji
 * restart, repozitoriji i popis paketa za tablicu u GUI-ju. Statičke metode čitaju izlaz naredbi s noda (vidi
 * {@link OsUpdateService}); ne pokreću ništa.
 */
public record OsUpdateStatus(String node, int available, int security, boolean rebootRequired, String kernel,
        Instant lastBoot, List<String> repos, Instant checkedAt, List<PackageUpdate> packages) {

    /**
     * Paket koji čeka ažuriranje. {@code name} je na RHEL obitelji {@code ime.arh} (kako ga ispisuje dnf), na Debianu
     * ime paketa. {@code current} je instalirana inačica (može biti null ako je nepoznata).
     */
    public record PackageUpdate(String name, String current, String available, boolean security) {}

    /** Paketi bez stanja noda (zajednički dio dnf i apt rezultata). */
    record Packages(List<PackageUpdate> list) {

        int security() {
            return (int) list.stream().filter(PackageUpdate::security).count();
        }
    }

    // ---- RHEL obitelj (dnf) ----

    /**
     * {@code dnf -q check-update --refresh} (izlaz 100: ima ažuriranja): retci {@code ime.arh inačica repo}; predugo ime
     * dnf prelama u novi redak, pa se riječi čitaju kao niz trojki. Odjeljak "Obsoleting Packages" se ne broji (isti
     * paketi su već na popisu). {@code updateinfo} je izlaz {@code dnf -q updateinfo list --security} (retci
     * {@code ADVISORY Težina/Sec. ime-inačica-izdanje.arh}), a {@code rpmQa} izlaz {@code rpm -qa} s retcima
     * {@code ime.arh [epoha:]inačica-izdanje} (trenutne inačice).
     */
    static Packages dnf(String checkUpdate, String updateinfo, String rpmQa) {
        Set<String> securityNames = new LinkedHashSet<>();
        for (String line : updateinfo.split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length != 3 || !t[1].endsWith("/Sec.")) continue;
            String na = nameArch(t[2]);
            if (na != null) securityNames.add(na);
        }
        Map<String, String> installed = new HashMap<>();
        for (String line : rpmQa.split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length == 2) installed.merge(t[0], t[1], (a, b) -> a + ", " + b);
        }
        List<PackageUpdate> out = new ArrayList<>();
        List<String> words = new ArrayList<>();
        for (String line : checkUpdate.split("\n")) {
            String l = line.strip();
            if (l.startsWith("Obsoleting Packages") || l.startsWith("Security:")) break;
            if (l.isEmpty()) continue;
            for (String w : l.split("\\s+")) words.add(w);
            while (words.size() >= 3) {
                String name = words.remove(0);
                String version = words.remove(0);
                words.remove(0); // repo
                if (!name.contains(".")) continue;
                out.add(new PackageUpdate(name, installed.get(name), version, securityNames.contains(name)));
            }
        }
        return new Packages(out);
    }

    /** {@code ime-[epoha:]inačica-izdanje.arh} → {@code ime.arh}; null ako nije u tom obliku. */
    static String nameArch(String nevra) {
        int dot = nevra.lastIndexOf('.');
        if (dot < 0) return null;
        String arch = nevra.substring(dot + 1);
        String nvr = nevra.substring(0, dot);
        int rel = nvr.lastIndexOf('-');
        if (rel < 0) return null;
        int ver = nvr.lastIndexOf('-', rel - 1);
        if (ver <= 0) return null;
        return nvr.substring(0, ver) + "." + arch;
    }

    /**
     * {@code dnf -q needs-restarting -r}: izlaz 1 s "Reboot is required" znači da restart treba, izlaz 0 s "Reboot
     * should not be necessary" da ne treba. Inače (nema dodatka dnf-plugins-core) null: pozivatelj uspoređuje kernel.
     */
    static Boolean needsRestarting(int exit, String output) {
        if (exit == 1 && output.contains("Reboot is required")) return true;
        if (exit == 0 && output.contains("Reboot should not be necessary")) return false;
        return null;
    }

    /** {@code dnf -q repolist --enabled}: id repozitorija iz prvog stupca, bez zaglavlja. */
    static List<String> dnfRepos(String repolist) {
        List<String> out = new ArrayList<>();
        for (String line : repolist.split("\n")) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith("repo id")) continue;
            out.add(l.split("\\s+")[0]);
        }
        return out;
    }

    // ---- Debian obitelj (apt) ----

    private static final Pattern APT_UPGRADABLE = Pattern.compile(
            "^(\\S+?)/(\\S+) (\\S+) \\S+(?: \\[upgradable from: ([^\\]]+)\\])?$");

    /**
     * {@code apt list --upgradable} (nakon {@code apt-get update -q}): retci
     * {@code ime/suite[,suite] inačica arh [upgradable from: stara]}. Sigurnosno je ažuriranje iz suitea koji
     * završava na {@code -security} (Ubuntu {@code noble-security}, Debian {@code bookworm-security} ili
     * {@code oldstable-security}).
     */
    static Packages apt(String upgradable) {
        List<PackageUpdate> out = new ArrayList<>();
        for (String line : upgradable.split("\n")) {
            Matcher m = APT_UPGRADABLE.matcher(line.strip());
            if (!m.matches()) continue;
            boolean sec = false;
            for (String suite : m.group(2).split(",")) {
                if (suite.endsWith("-security")) sec = true;
            }
            out.add(new PackageUpdate(m.group(1), m.group(4), m.group(3), sec));
        }
        return new Packages(out);
    }

    private static final Pattern APT_POLICY_SOURCE = Pattern.compile("^\\d+ ((?:https?|file|ftp|cdrom)\\S*) (\\S+) ");

    /**
     * {@code apt-cache policy}: izvori u obliku {@code URL suite} (bez komponente), redom i bez ponavljanja; npr.
     * {@code http://security.ubuntu.com/ubuntu noble-security}.
     */
    static List<String> aptRepos(String policy) {
        Set<String> out = new LinkedHashSet<>();
        for (String line : policy.split("\n")) {
            Matcher m = APT_POLICY_SOURCE.matcher(line.strip());
            if (!m.find()) continue;
            String suite = m.group(2);
            int slash = suite.indexOf('/');
            out.add(m.group(1) + " " + (slash < 0 ? suite : suite.substring(0, slash)));
        }
        return List.copyOf(out);
    }

    /** Najprije sigurnosni paketi, pa po imenu. */
    static List<PackageUpdate> sorted(List<PackageUpdate> list) {
        return list.stream().sorted(Comparator.comparing((PackageUpdate p) -> !p.security())
                .thenComparing(PackageUpdate::name)).toList();
    }
}
