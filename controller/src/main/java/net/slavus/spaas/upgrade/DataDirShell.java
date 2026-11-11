package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;

/**
 * Jedine skripte (POSIX sh na hostu noda) koje premještaju direktorije podataka; koriste ih nova glavna verzija
 * Postgresa ({@link PostgresMajorUpgrade}) i povratak na stanje prije ({@link KeptDirRollback}, {@link PgDataLayout}).
 *
 * <ul>
 *   <li>{@link #RENAME_FN}: samo preimenovanje ({@code rename(2)}), nikad kopija: GNU {@code mv --no-copy}, perl ili
 *       python3; bez njih funkcija vraća {@value #NO_TOOL_EXIT} i ništa se ne premješta (BusyBox {@code mv} bi na
 *       drugom mountu kopirao pa brisao izvor).</li>
 *   <li>{@link #MNT_FN} i {@link #sameMount}: mount putanje po {@code /proc/self/mountinfo} (najdulji prefiks
 *       razriješene putanje, ID mounta), pa se razlikuju i bind mountovi istog uređaja.</li>
 *   <li>svako premještanje provjerava {@code dev:inode} prije i poslije; povratak premješta samo direktorij s
 *       upisanim inodeom i javlja kad na izvornoj putanji ostane nešto drugo ({@code SOURCE_LEFT}).</li>
 *   <li>{@link #bounded}: skripta koju node sam prekida nakon roka, da ne radi dalje dok kontroler već vraća stanje.</li>
 * </ul>
 */
public final class DataDirShell {

    /** Direktoriji nisu na istom mountu ili je direktorij podataka sam mount. */
    public static final int CROSS_MOUNT_EXIT = 3;
    /** Direktorij nije onaj upisani (drugi inode), ili cilj nakon preimenovanja nema izvorni inode. */
    public static final int INODE_MISMATCH_EXIT = 6;
    /** Stari direktorij nije u {@code _old} (povratak). */
    public static final int SOURCE_MISSING_EXIT = 7;
    /** Nema alata za preimenovanje bez kopiranja. */
    public static final int NO_TOOL_EXIT = 9;
    /** Premještanje nije ni počelo (provjere prije preimenovanja): sigurno ništa nije premješteno. */
    public static final int NOT_MOVED_EXIT = 10;
    /** Preimenovanje nije uspjelo ({@code rename(2)} je atomaran): sigurno ništa nije premješteno. */
    public static final int RENAME_FAILED_EXIT = 11;

    /** Shell funkcija {@code rn <iz> <u>}: vidi opis klase. */
    public static final String RENAME_FN = "rn() { if mv --help 2>&1 | grep -q -e --no-copy; then mv --no-copy -T --"
            + " \"$1\" \"$2\"; elif command -v perl >/dev/null 2>&1; then perl -e 'rename($ARGV[0], $ARGV[1]) or die"
            + " \"rename: $!\\n\"' \"$1\" \"$2\"; elif command -v python3 >/dev/null 2>&1; then python3 -c 'import os,"
            + " sys; os.rename(sys.argv[1], sys.argv[2])' \"$1\" \"$2\"; else echo 'na nodeu nema alata za"
            + " preimenovanje bez kopiranja (perl, python3 ili mv --no-copy)' >&2; return " + NO_TOOL_EXIT + "; fi;"
            + " }; ";

    /**
     * Shell funkcija {@code mnt <putanja>}: ispisuje {@code <id> <točka mounta>} mounta u kojem je razriješena
     * putanja (najdulji prefiks; od naslaganih mountova na istoj točki gornji). {@code SPAAS_MOUNTINFO} zamjenjuje
     * {@code /proc/self/mountinfo} (testovi). Iz mountinfo se dekodira samo {@code \040} (razmak); točka mounta s
     * tabom, novim retkom ili {@code \\} ({@code \011}, {@code \012}, {@code \134}) se ne prepozna. To je obrana u
     * dubinu: preimenovanje je ionako samo {@code rename(2)} (preko mountova ne uspijeva) uz provjeru inodea.
     */
    public static final String MNT_FN = "mnt() { p=\"$(readlink -f -- \"$1\")\" || return 1; awk -v p=\"$p\" '{ m ="
            + " $5; gsub(/\\\\040/, \" \", m); if (m == p || m == \"/\" || index(p, m \"/\") == 1) { if (length(m) >= l)"
            + " { l = length(m); r = $1 \" \" m } } } END { if (r == \"\") exit 1; print r }'"
            + " \"${SPAAS_MOUNTINFO:-/proc/self/mountinfo}\"; }; ";

    private DataDirShell() {}

    /** {@code script} u {@code sh -c} pod rokom na nodeu ({@link RegistryPull#bounded}). */
    public static String bounded(Duration limit, String script) {
        return RegistryPull.bounded(limit, "sh -c " + quote(script));
    }

    /** {@code stat -c %d:%i} putanje (uređaj i inode); {@code quoted} je već citirana putanja. */
    static String inodeOf(String quoted) {
        return "\"$(stat -c %d:%i -- " + quoted + ")\"";
    }

    /**
     * Uvjet (nakon {@link #MNT_FN}): {@code data} i {@code other} su u istom mountu, a {@code data} nije sam točka
     * mounta; inače izlaz {@value #CROSS_MOUNT_EXIT} s porukom.
     */
    public static String sameMount(String data, String other) {
        String d = quote(data);
        return "md=\"$(mnt " + d + ")\" && mo=\"$(mnt " + quote(other) + ")\" || { echo 'mount nije pročitan' >&2;"
                + " exit " + CROSS_MOUNT_EXIT + "; }; "
                + "if [ \"${md%% *}\" != \"${mo%% *}\" ] || [ \"${md#* }\" = \"$(readlink -f -- " + d + ")\" ]; then"
                + " echo 'direktorij podataka nije na istom mountu kao _old (ili je sam mount); preimenovanje bi"
                + " kopiralo' >&2; exit " + CROSS_MOUNT_EXIT + "; fi; ";
    }

    /**
     * Zajedničke provjere prije premještanja (s {@link #MNT_FN}): {@code <svcDir>/_data/<dataDir>} postoji, nije
     * simbolička veza ni dio putanje kroz nju (izlaz 5); {@code _old/} se stvara i nije simbolička veza (izlaz 4); isti
     * uređaj i mount ({@value #CROSS_MOUNT_EXIT}). U skripti ostavlja {@code $r} (razriješen {@code svcDir}).
     */
    static String dataChecks(String svcDir, String dataDir) {
        String d = quote(svcDir + "/_data/" + dataDir);
        String old = quote(svcDir + "/_old");
        return MNT_FN
                + "if [ -L " + d + " ] || [ ! -d " + d + " ]; then echo 'direktorij podataka ne postoji ili je"
                + " simbolička veza' >&2; exit 5; fi; "
                + "r=\"$(readlink -f -- " + quote(svcDir) + ")\"; if [ \"$(readlink -f -- " + d + ")\" != \"$r\"/_data/"
                + quote(dataDir) + " ]; then echo 'putanja prolazi kroz simboličku vezu' >&2; exit 5; fi; "
                + "if [ -L " + old + " ]; then echo '_old je simbolička veza' >&2; exit 4; fi; "
                + "mkdir -p -- " + old + " || exit 1; "
                + "if [ -L " + old + " ] || [ ! -d " + old + " ]; then echo '_old nije direktorij' >&2; exit 4; fi; "
                + "if [ \"$(stat -c %d -- " + d + ")\" != \"$(stat -c %d -- " + old + ")\" ]; then echo 'direktorij"
                + " podataka nije na istom uređaju kao _old' >&2; exit " + CROSS_MOUNT_EXIT + "; fi; "
                + sameMount(svcDir + "/_data/" + dataDir, svcDir + "/_old");
    }

    /**
     * {@code data} (s upisanim {@code inode}) se preimenuje u {@code aside}; nakon toga {@code aside} ima isti inode.
     * Izlaz {@value #NOT_MOVED_EXIT} ili {@value #RENAME_FAILED_EXIT}: sigurno ništa nije premješteno;
     * {@value #INODE_MISMATCH_EXIT} nakon preimenovanja: cilj nije izvorni direktorij.
     */
    public static String putAside(String data, String aside, String inode) {
        String d = quote(data);
        String a = quote(aside);
        String exp = quote(inode);
        return RENAME_FN
                + "if [ -L " + d + " ] || [ ! -d " + d + " ] || [ -e " + a + " ] || [ -L " + a + " ]; then echo"
                + " 'direktorij se promijenio' >&2; exit " + NOT_MOVED_EXIT + "; fi; "
                + "if [ " + inodeOf(d) + " != " + exp + " ]; then echo 'direktorij podataka nije onaj provjereni' >&2;"
                + " exit " + NOT_MOVED_EXIT + "; fi; "
                + "rn " + d + " " + a + " || exit " + RENAME_FAILED_EXIT + "; "
                + "if [ -L " + a + " ] || [ " + inodeOf(a) + " != " + exp + " ]; then echo 'cilj nema isti inode"
                + " (kopija umjesto preimenovanja)' >&2; exit " + INODE_MISMATCH_EXIT + "; fi";
    }

    /**
     * Provjera prije premještanja cijelog direktorija servisa {@code dir} u {@code dest} (npr.
     * {@code <base>/.spaas-moved/<svc>-<ts>}), bez promjene osim {@code mkdir -p} roditelja cilja: {@code dir} postoji i
     * nije simbolička veza (izlaz 5), roditelj cilja nije simbolička veza, a cilj ne postoji (izlaz 4), isti uređaj i
     * mount, a {@code dir} nije sam točka mounta ({@value #CROSS_MOUNT_EXIT}). Ispisuje {@code dev:inode} od
     * {@code dir}, za upis prije {@link #putAside}.
     */
    public static String movePreflight(String dir, String dest) {
        String d = quote(dir);
        String parent = quote(dest.substring(0, dest.lastIndexOf('/')));
        String t = quote(dest);
        return MNT_FN
                + "if [ -L " + d + " ] || [ ! -d " + d + " ]; then echo 'direktorij servisa ne postoji ili je"
                + " simbolička veza' >&2; exit 5; fi; "
                + "if [ -L " + parent + " ]; then echo 'roditelj cilja je simbolička veza' >&2; exit 4; fi; "
                + "mkdir -p -- " + parent + " || exit 1; "
                + "if [ -L " + parent + " ] || [ ! -d " + parent + " ]; then echo 'roditelj cilja nije direktorij' >&2;"
                + " exit 4; fi; "
                + "if [ -e " + t + " ] || [ -L " + t + " ]; then echo 'cilj već postoji' >&2; exit 4; fi; "
                + "if [ \"$(stat -c %d -- " + d + ")\" != \"$(stat -c %d -- " + parent + ")\" ]; then echo 'direktorij"
                + " servisa nije na istom uređaju kao cilj' >&2; exit " + CROSS_MOUNT_EXIT + "; fi; "
                + sameMount(dir, dest.substring(0, dest.lastIndexOf('/')))
                + "echo " + inodeOf(d);
    }

    /** Novi prazni {@code data} (0700) s vlasnikom {@code owner} ({@code spaas.owner}), inače vlasnikom {@code aside}. */
    static String mkEmpty(String data, String owner, String aside) {
        String d = quote(data);
        return "mkdir -m 700 -- " + d + " && " + (owner != null ? "chown " + owner + " -- " + d
                : "chown \"$(stat -c %u:%g -- " + quote(aside) + ")\" -- " + d);
    }

    /** Stari direktorij {@code src} (upisani {@code inode}) na mjesto {@code data}, koje mora biti prazno mjesto. */
    static String bringIn(String src, String data, String inode) {
        String s = quote(src);
        String d = quote(data);
        String exp = quote(inode);
        return RENAME_FN
                + "if [ -L " + s + " ] || [ -e " + d + " ] || [ -L " + d + " ]; then echo 'na mjestu podataka nešto"
                + " postoji ili je stari direktorij simbolička veza' >&2; exit 4; fi; "
                + "if [ ! -d " + s + " ] || [ " + inodeOf(s) + " != " + exp + " ]; then echo 'stari direktorij nije"
                + " onaj upisani' >&2; exit " + INODE_MISMATCH_EXIT + "; fi; "
                + "rn " + s + " " + d + " || exit 1; "
                + "if [ " + inodeOf(d) + " != " + exp + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2;"
                + " exit " + INODE_MISMATCH_EXIT + "; fi";
    }

    /**
     * Vraćanje direktorija s upisanim {@code inode} iz {@code aside} u {@code data}, smije se ponoviti:
     * <ul>
     *   <li>ako je u {@code data} već taj direktorij, ništa se ne premješta;</li>
     *   <li>inače {@code aside} mora imati upisani inode ({@value #INODE_MISMATCH_EXIT}, bez njega
     *       {@value #SOURCE_MISSING_EXIT}); ono što je u {@code data} ide u {@code failed} (ispisuje
     *       {@code FAILED_KEPT} odmah), a {@code aside} na mjesto.</li>
     * </ul>
     * Ništa se ne briše ni ne prepisuje. Na kraju u {@code data} mora biti upisani inode; ispisuje {@code FAILED_KEPT}
     * kad {@code failed} postoji i {@code SOURCE_LEFT} kad na putanji {@code aside} i dalje nešto postoji (drugi inode).
     */
    static String restoreAside(String data, String aside, String inode, String failed) {
        String d = quote(data);
        String a = quote(aside);
        String f = quote(failed);
        String exp = quote(inode);
        return RENAME_FN
                + "if [ -L " + d + " ] || [ -L " + a + " ] || [ -L " + f + " ]; then echo 'simbolička veza' >&2;"
                + " exit 5; fi; "
                + "if [ -e " + d + " ] && [ " + inodeOf(d) + " = " + exp + " ]; then :; else "
                + "if [ ! -d " + a + " ]; then echo 'direktorij nije u _old' >&2; exit " + SOURCE_MISSING_EXIT + "; fi; "
                + "if [ " + inodeOf(a) + " != " + exp + " ]; then echo 'u _old nije upisani direktorij (drugi inode)'"
                + " >&2; exit " + INODE_MISMATCH_EXIT + "; fi; "
                + "if [ -e " + d + " ]; then if [ -e " + f + " ]; then echo 'cilj već postoji: " + failed + "' >&2;"
                + " exit 4; fi; rn " + d + " " + f + " || exit 1; echo FAILED_KEPT; fi; "
                + "rn " + a + " " + d + " || exit 1; fi; "
                + "if [ " + inodeOf(d) + " != " + exp + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2;"
                + " exit " + INODE_MISMATCH_EXIT + "; fi; "
                + "if [ -e " + f + " ]; then echo FAILED_KEPT; fi; "
                + "if [ -e " + a + " ] || [ -L " + a + " ]; then echo SOURCE_LEFT; fi";
    }

    /**
     * Povratak načina kept-dir, smije se ponoviti: ako je u {@code data} već trenutni direktorij ({@code cur}), ništa;
     * inače stari ({@code keptInode}) iz {@code data} natrag u {@code keptPath} (ako je ondje), pa {@code aside}
     * (mora imati {@code cur}) na mjesto. Ništa se ne briše ni ne prepisuje; ispisuje {@code SOURCE_LEFT} kad na
     * putanji {@code aside} i dalje nešto postoji.
     */
    static String undoKept(String data, String aside, String cur, String keptPath, String keptInode) {
        String d = quote(data);
        String a = quote(aside);
        String k = quote(keptPath);
        String c = quote(cur);
        return RENAME_FN
                + "if [ -L " + d + " ] || [ -L " + a + " ] || [ -L " + k + " ]; then echo 'simbolička veza' >&2;"
                + " exit 5; fi; "
                + "if [ -e " + d + " ] && [ " + inodeOf(d) + " = " + c + " ]; then :; else "
                + "if [ -e " + d + " ]; then if [ " + inodeOf(d) + " = " + quote(keptInode) + " ] && [ ! -e " + k
                + " ]; then rn " + d + " " + k + " || exit 1; else echo 'u _data je nepoznat direktorij' >&2; exit "
                + INODE_MISMATCH_EXIT + "; fi; fi; "
                + "if [ ! -d " + a + " ] || [ " + inodeOf(a) + " != " + c + " ]; then echo 'trenutni direktorij nije u"
                + " _old' >&2; exit " + SOURCE_MISSING_EXIT + "; fi; "
                + "rn " + a + " " + d + " || exit 1; fi; "
                + "if [ " + inodeOf(d) + " != " + c + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2; exit "
                + INODE_MISMATCH_EXIT + "; fi; "
                + "if [ -e " + a + " ] || [ -L " + a + " ]; then echo SOURCE_LEFT; fi";
    }

    /**
     * Provjera prije povratka (bez promjene osim {@code mkdir -p _old}): {@link #dataChecks}, {@code aside} ne
     * postoji, uz {@code keptPath} i on postoji kao pravi direktorij u {@code _old/} na istom uređaju. Ispisuje
     * {@code dev:inode} podataka (i starog direktorija).
     */
    static String rollbackPreflight(String svcDir, String dataDir, String aside, String keptPath) {
        String d = quote(svcDir + "/_data/" + dataDir);
        String a = quote(aside);
        StringBuilder sb = new StringBuilder(dataChecks(svcDir, dataDir))
                .append("if [ -e ").append(a).append(" ] || [ -L ").append(a).append(" ]; then echo 'cilj već")
                .append(" postoji' >&2; exit 4; fi; ");
        if (keptPath != null) {
            String k = quote(keptPath);
            String name = keptPath.substring(keptPath.lastIndexOf('/') + 1);
            sb.append("if [ -L ").append(k).append(" ] || [ ! -d ").append(k).append(" ]; then echo 'stari")
                    .append(" direktorij ne postoji ili je simbolička veza' >&2; exit ").append(SOURCE_MISSING_EXIT)
                    .append("; fi; ")
                    .append("if [ \"$(readlink -f -- ").append(k).append(")\" != \"$r\"/_old/").append(quote(name))
                    .append(" ]; then echo 'putanja starog direktorija prolazi kroz simboličku vezu' >&2; exit 5; fi; ")
                    .append("if [ \"$(stat -c %d -- ").append(k).append(")\" != \"$(stat -c %d -- ").append(d)
                    .append(")\" ]; then echo 'stari direktorij nije na istom uređaju' >&2; exit ")
                    .append(CROSS_MOUNT_EXIT).append("; fi; ")
                    .append("echo ").append(inodeOf(d)).append(" ").append(inodeOf(k));
        } else {
            sb.append("echo ").append(inodeOf(d));
        }
        return sb.toString();
    }
}
