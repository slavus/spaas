package net.slavus.spaas.metrics;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Parser uzoraka kolektora {@code spaas-metrics} (isti format šalje agent u planu 9). Jedan ili više uzoraka zaredom:
 *
 * <pre>
 * &#64;sample &lt;ts&gt; 1
 * &#64;stat     prvi redak /proc/stat
 * &#64;load     /proc/loadavg
 * &#64;mem      MemTotal i MemAvailable iz /proc/meminfo
 * &#64;df       mount \t ukupno \t zauzeto (bajtovi)
 * &#64;net      /proc/net/dev
 * &#64;ps       ID \t ime \t stanje \t projekt \t compose servis
 * &#64;stats    ID \t CPUPerc \t MemUsage
 * &#64;caddy    Prometheus tekst (samo edge)
 * &#64;du &lt;ts&gt; bajtovi \t data|backups \t servis
 * &#64;err &lt;sekcija&gt; &lt;poruka&gt;
 * &#64;end
 * </pre>
 *
 * Obrađuje redak po redak; u heapu je samo uzorak koji se upravo čita. Uzorak bez {@code @end} ili s nepoznatom
 * verzijom se preskače. Nepoznata sekcija i oštećen redak se preskaču i broje u {@link #skippedLines()}. Granice
 * drže heap ograničenim i kad je ulaz neispravan: redak do {@value #MAX_LINE} znakova, a uzorak s više od
 * {@value #MAX_CONTAINERS} kontejnera (ili sučelja, datotečnih sustava, servisa u {@code @du} preko svojih granica) se
 * odbacuje. {@code memTotal} i {@code memAvailable} su -1 kad ih {@code @mem} nema.
 */
public class SampleParser {

    public static final int VERSION = 1;
    /** Najdulji redak u znakovima; dulji se preskače (i broji) bez čitanja u heap. */
    static final int MAX_LINE = 64 * 1024;
    /** Najviše kontejnera ({@code @ps}, {@code @stats}) po uzorku; više znači da se uzorak odbacuje. */
    static final int MAX_CONTAINERS = 2000;
    static final int MAX_INTERFACES = 512;
    static final int MAX_FILESYSTEMS = 64;
    /** Najviše servisa po vrsti u {@code @du}. */
    static final int MAX_DU = 5000;
    /** Najviše sekcija s {@code @err} po uzorku i najdulja poruka. */
    static final int MAX_ERRORS = 16;
    static final int MAX_ERROR = 200;

    private final java.util.function.Function<String, String> hostKey;
    private long skipped;
    private long maxTs = -1;

    /**
     * Najveći ts iz zaglavlja {@code @sample} (i uzorka koji je odbačen kao oštećen); -1 bez zaglavlja. Kursor čitanja
     * ide preko njega, pa paket samo oštećenih uzoraka ne zaustavlja čitanje.
     */
    public long maxTs() {
        return maxTs;
    }

    /** Sve domene iz {@code @caddy} se zadržavaju (testovi, alati). */
    public SampleParser() {
        this((Predicate<String>) h -> true);
    }

    /**
     * {@code knownHost} su domene konfigurirane u klasteru (mala slova, bez porta); ostale se broje pod
     * {@link CaddyCounters#OTHER}. Više od {@link CaddyCounters#MAX_HOSTS} domena u uzorku znači uzorak bez prometa.
     */
    public SampleParser(Predicate<String> knownHost) {
        this.hostKey = h -> knownHost.test(h) ? h : null;
    }

    private SampleParser(java.util.function.Function<String, String> hostKey) {
        this.hostKey = hostKey;
    }

    /**
     * Parser s ključem serije domene ({@link CaddyCounters.Builder#keyed}): domena, wildcard stranice kojoj pripada
     * ili null ({@link CaddyCounters#OTHER}).
     */
    public static SampleParser keyed(java.util.function.Function<String, String> hostKey) {
        return new SampleParser(hostKey);
    }

    private enum Section { NONE, STAT, LOAD, MEM, DF, NET, PS, STATS, CADDY, DU, UNKNOWN }

    /** Uzorak u izgradnji. */
    private static final class Acc {
        final long ts;
        Sample.CpuTimes cpu;
        double load1;
        long memTotal = -1;
        long memAvailable = -1;
        /** Sekcija premašuje granicu: uzorak se odbacuje. */
        boolean overflow;
        final List<Sample.Fs> fs = new ArrayList<>();
        final Map<String, Sample.NetDev> net = new LinkedHashMap<>();
        final List<Sample.Ps> ps = new ArrayList<>();
        final Map<String, Sample.CtrStat> stats = new LinkedHashMap<>();
        CaddyCounters.Builder caddy;
        long duTs = -1;
        Map<String, Long> duData;
        Map<String, Long> duBackups;
        final Map<String, String> errors = new LinkedHashMap<>();

        Acc(long ts) {
            this.ts = ts;
        }

        Sample build() {
            Sample.Du du = duTs < 0 ? null : new Sample.Du(duTs, Map.copyOf(duData), Map.copyOf(duBackups));
            // preljev domena: uzorak bez prometa (kao @err caddy), sljedeći dobar je nova osnova
            CaddyCounters c = caddy == null || caddy.overflow() ? null : caddy.build();
            return new Sample(ts, cpu, load1, memTotal, memAvailable, List.copyOf(fs), Map.copyOf(net),
                    List.copyOf(ps), Map.copyOf(stats), c, du, Map.copyOf(errors));
        }
    }

    /** Oznaka predugog retka (usporedba po referenci). */
    private static final String TOO_LONG = new String("\u0000predugo");

    /** Redak do {@value #MAX_LINE} znakova; ostatak duljeg se pročita i odbaci, a vraća se {@link #TOO_LONG}. */
    static String readLine(BufferedReader in) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        boolean tooLong = false;
        int ch;
        while ((ch = in.read()) >= 0) {
            if (ch == '\n') {
                break;
            }
            if (sb.length() < MAX_LINE) {
                sb.append((char) ch);
            } else {
                tooLong = true;
            }
        }
        if (ch < 0 && sb.isEmpty() && !tooLong) {
            return null;
        }
        if (tooLong) {
            return TOO_LONG;
        }
        int n = sb.length();
        if (n > 0 && sb.charAt(n - 1) == '\r') {
            sb.setLength(n - 1);
        }
        return sb.toString();
    }

    public void parse(BufferedReader in, Consumer<Sample> out) throws IOException {
        Acc cur = null;
        boolean skipSample = false;
        Section section = Section.NONE;
        for (String line; (line = readLine(in)) != null; ) {
            if (line == TOO_LONG) {
                skipped++;
                continue;
            }
            if (line.startsWith("@")) {
                String[] t = line.substring(1).split("\\s+");
                String directive = t[0];
                switch (directive) {
                    case "sample" -> {
                        if (cur != null) {
                            // prethodni uzorak nema @end
                            skipped++;
                        }
                        cur = null;
                        skipSample = false;
                        section = Section.NONE;
                        Long ts = t.length >= 3 ? parseLong(t[1]) : null;
                        if (t.length >= 2 && parseLong(t[1]) != null) {
                            maxTs = Math.max(maxTs, parseLong(t[1]));
                        }
                        Long version = t.length >= 3 ? parseLong(t[2]) : null;
                        if (ts == null || version == null || version != VERSION) {
                            skipSample = true;
                            skipped++;
                        } else {
                            cur = new Acc(ts);
                        }
                    }
                    case "end" -> {
                        if (cur != null && cur.overflow) {
                            skipped++;
                        } else if (cur != null) {
                            out.accept(cur.build());
                        } else if (!skipSample) {
                            skipped++;
                        }
                        cur = null;
                        skipSample = false;
                        section = Section.NONE;
                    }
                    // greška sekcije na nodeu: sekcija ostaje prazna, poruka se pamti (najviše MAX_ERRORS sekcija)
                    case "err" -> {
                        if (cur != null && t.length >= 2 && cur.errors.size() < MAX_ERRORS) {
                            String msg = line.substring(1 + directive.length()).strip();
                            msg = msg.substring(Math.min(msg.length(), t[1].length())).strip();
                            cur.errors.put(t[1], msg.length() > MAX_ERROR ? msg.substring(0, MAX_ERROR) : msg);
                        }
                    }
                    default -> {
                        // nepoznata sekcija: broje se njeni retci (line vraća false)
                        section = section(directive);
                        if (section == Section.DU && cur != null) {
                            Long ts = t.length >= 2 ? parseLong(t[1]) : null;
                            if (ts == null) {
                                skipped++;
                                section = Section.UNKNOWN;
                            } else {
                                cur.duTs = ts;
                                cur.duData = new LinkedHashMap<>();
                                cur.duBackups = new LinkedHashMap<>();
                            }
                        } else if (section == Section.CADDY && cur != null) {
                            cur.caddy = CaddyCounters.Builder.keyed(hostKey, CaddyCounters.MAX_HOSTS);
                        }
                    }
                }
                continue;
            }
            if (cur == null) {
                if (!skipSample && !line.isBlank()) {
                    skipped++;
                }
                continue;
            }
            if (cur.overflow) {
                continue;
            }
            if (full(cur, section)) {
                // uzorak preko granice se odbacuje cijeli (broji se jednom, kod @end)
                cur.overflow = true;
                cur.fs.clear();
                cur.net.clear();
                cur.ps.clear();
                cur.stats.clear();
                cur.caddy = null;
                cur.duData = null;
                cur.duBackups = null;
                continue;
            }
            if (!line(cur, section, line)) {
                skipped++;
            }
        }
        if (cur != null) {
            // zadnji uzorak bez @end (kolektor ga još piše ili je prekinut)
            skipped++;
        }
    }

    public long skippedLines() {
        return skipped;
    }

    /** Sekcija je već puna, pa bi sljedeći redak prešao granicu. */
    private static boolean full(Acc a, Section section) {
        return switch (section) {
            case DF -> a.fs.size() >= MAX_FILESYSTEMS;
            case NET -> a.net.size() >= MAX_INTERFACES;
            case PS -> a.ps.size() >= MAX_CONTAINERS;
            case STATS -> a.stats.size() >= MAX_CONTAINERS;
            case DU -> a.duData != null && (a.duData.size() >= MAX_DU || a.duBackups.size() >= MAX_DU);
            default -> false;
        };
    }

    private static Section section(String name) {
        return switch (name) {
            case "stat" -> Section.STAT;
            case "load" -> Section.LOAD;
            case "mem" -> Section.MEM;
            case "df" -> Section.DF;
            case "net" -> Section.NET;
            case "ps" -> Section.PS;
            case "stats" -> Section.STATS;
            case "caddy" -> Section.CADDY;
            case "du" -> Section.DU;
            default -> Section.UNKNOWN;
        };
    }

    /** Redak sekcije; false kad je oštećen ili izvan poznate sekcije. */
    private static boolean line(Acc a, Section section, String line) {
        switch (section) {
            case STAT -> {
                return stat(a, line);
            }
            case LOAD -> {
                String[] t = line.strip().split("\\s+");
                Double v = parseDouble(t[0]);
                if (v == null) {
                    return false;
                }
                a.load1 = v;
                return true;
            }
            case MEM -> {
                return mem(a, line);
            }
            case DF -> {
                return df(a, line);
            }
            case NET -> {
                return net(a, line);
            }
            case PS -> {
                // projekt i compose servis su prazni izvan composea (prazna polja na kraju mogu i nedostajati)
                String[] t = line.split("\t", -1);
                if (t.length < 3 || t.length > 5 || t[0].isEmpty() || t[1].isEmpty()) {
                    return false;
                }
                a.ps.add(new Sample.Ps(t[0], t[1], t[2], t.length > 3 ? emptyToNull(t[3]) : null,
                        t.length > 4 ? emptyToNull(t[4]) : null));
                return true;
            }
            case STATS -> {
                return stats(a, line);
            }
            case CADDY -> {
                return a.caddy.line(line);
            }
            case DU -> {
                String[] t = line.split("\t", -1);
                Long bytes = t.length == 3 ? parseLong(t[0]) : null;
                if (bytes == null || t[2].isEmpty()) {
                    return false;
                }
                switch (t[1]) {
                    case "data" -> a.duData.put(t[2], bytes);
                    case "backups" -> a.duBackups.put(t[2], bytes);
                    default -> {
                        return false;
                    }
                }
                return true;
            }
            default -> {
                return line.isBlank() && section != Section.UNKNOWN;
            }
        }
    }

    /** {@code cpu  user nice system idle iowait irq softirq steal [guest guest_nice]} (guest je već u user). */
    private static boolean stat(Acc a, String line) {
        String[] t = line.strip().split("\\s+");
        if (t.length < 9 || !t[0].equals("cpu")) {
            return false;
        }
        long[] v = new long[8];
        for (int i = 0; i < 8; i++) {
            Long x = parseLong(t[i + 1]);
            if (x == null) {
                return false;
            }
            v[i] = x;
        }
        long idle = v[3] + v[4];
        long busy = v[0] + v[1] + v[2] + v[5] + v[6] + v[7];
        a.cpu = new Sample.CpuTimes(busy, busy + idle);
        return true;
    }

    private static boolean mem(Acc a, String line) {
        String[] t = line.strip().split("\\s+");
        if (t.length < 2) {
            return false;
        }
        Long v = parseLong(t[1]);
        if (v == null) {
            return false;
        }
        long bytes = t.length >= 3 && t[2].equalsIgnoreCase("kB") ? v * 1024 : v;
        switch (t[0]) {
            case "MemTotal:" -> a.memTotal = bytes;
            case "MemAvailable:" -> a.memAvailable = bytes;
            default -> {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code mount \t ukupno \t zauzeto \t slobodno} (kolektor od plana 8) ili {@code mount \t ukupno \t zauzeto}
     * (slobodno nepoznato); bez tabova zadnja dva polja su brojevi, a mount je ostatak.
     */
    private static boolean df(Acc a, String line) {
        if (line.indexOf('\t') >= 0) {
            String[] f = line.split("\t", -1);
            if (f.length != 3 && f.length != 4 || f[0].isEmpty()) {
                return false;
            }
            Long total = parseLong(f[1].strip());
            Long used = parseLong(f[2].strip());
            Long avail = f.length == 4 ? parseLong(f[3].strip()) : Long.valueOf(-1);
            if (total == null || used == null || avail == null || total < 0 || used < 0
                    || f.length == 4 && avail < 0) {
                return false;
            }
            a.fs.add(new Sample.Fs(f[0], total, used, avail));
            return true;
        }
        String[] t = line.strip().split("\\s+");
        if (t.length < 3) {
            return false;
        }
        Long total = parseLong(t[t.length - 2]);
        Long used = parseLong(t[t.length - 1]);
        if (total == null || used == null) {
            return false;
        }
        String mount = String.join(" ", java.util.Arrays.copyOf(t, t.length - 2));
        a.fs.add(new Sample.Fs(mount, total, used));
        return true;
    }

    /** {@code /proc/net/dev}: zaglavlja (s {@code |}) se preskaču; rx bajtovi su 1. polje, tx 9. */
    private static boolean net(Acc a, String line) {
        if (line.indexOf('|') >= 0) {
            return true;
        }
        int colon = line.indexOf(':');
        if (colon < 0) {
            return false;
        }
        String iface = line.substring(0, colon).strip();
        String[] t = line.substring(colon + 1).strip().split("\\s+");
        if (iface.isEmpty() || t.length < 9) {
            return false;
        }
        Long rx = parseLong(t[0]);
        Long tx = parseLong(t[8]);
        if (rx == null || tx == null) {
            return false;
        }
        a.net.put(iface, new Sample.NetDev(rx, tx));
        return true;
    }

    /** {@code ID \t 1.25% \t 12.5MiB / 256MiB}. */
    private static boolean stats(Acc a, String line) {
        String[] t = line.split("\t", -1);
        if (t.length < 3) {
            return false;
        }
        String pct = t[1].strip();
        if (!pct.endsWith("%")) {
            return false;
        }
        Double cpu = parseDouble(pct.substring(0, pct.length() - 1));
        if (cpu == null) {
            return false;
        }
        String usage = t[2];
        int slash = usage.indexOf('/');
        try {
            long mem = DockerUnits.bytes(slash < 0 ? usage : usage.substring(0, slash));
            a.stats.put(t[0].strip(), new Sample.CtrStat(cpu, mem));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static Long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double parseDouble(String s) {
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
