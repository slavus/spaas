package net.slavus.spaas.metrics;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;

/**
 * Čitanje, provjera i pisanje {@code cluster/monitoring.yml}. Nema datoteke (ili je prazna): zadane vrijednosti.
 * Nepoznat ključ je greška (tipfeler ne smije tiho isključiti prag). Nadjačanje po nodeu navodi samo polja koja se
 * mijenjaju, a ostala su globalna. Pisanje je stabilno: pragovi, nodeovi po imenu (samo polja različita od
 * globalnih), obavijesti, uvijek istim redoslijedom ključeva.
 */
public final class MonitoringYaml {

    static final Set<String> SEVERITIES = Set.of("error", "warn", "off");
    static final Set<String> SECURITY = Set.of("starttls", "tls", "none");
    static final Set<String> FORMATS = Set.of("generic", "text");
    static final Pattern KIND = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    /** Adresa e-pošte bez razmaka i prijeloma reda (ništa se ne može dodati u zaglavlje poruke). */
    static final Pattern EMAIL = Pattern.compile("[^\\s@<>\",;]{1,64}@[A-Za-z0-9.-]{1,253}");
    static final Pattern HOST = Pattern.compile("[A-Za-z0-9.:\\[\\]/*-]{1,253}");
    static final Pattern USER = Pattern.compile("[^\\s]{1,256}");
    static final int MAX_LIST = 50;
    static final int MAX_REPEAT_HOURS = 24 * 30;

    /** Konfiguracija i greška datoteke (null kad je ispravna); uz grešku su konfiguracija zadane vrijednosti. */
    public record Loaded(MonitoringConfig config, String error) {}

    @RegisterForReflection
    @JsonPropertyOrder({"thresholds", "nodes", "notify"})
    record FileDto(ThresholdsDto thresholds, Map<String, ThresholdsDto> nodes,
            @JsonProperty("notify") NotifyDto notifications) {}

    @RegisterForReflection
    @JsonPropertyOrder({"cpu", "mem", "disk", "diskCritical", "cpuWindowMinutes"})
    record ThresholdsDto(Integer cpu, Integer mem, Integer disk, Integer diskCritical, Integer cpuWindowMinutes) {}

    @RegisterForReflection
    @JsonPropertyOrder({"minSeverity", "kinds", "repeatHours", "resolved", "email", "webhook", "allowHosts"})
    record NotifyDto(String minSeverity, List<String> kinds, Integer repeatHours, Boolean resolved, EmailDto email,
            WebhookDto webhook, List<String> allowHosts) {}

    @RegisterForReflection
    @JsonPropertyOrder({"host", "port", "security", "user", "from", "to"})
    record EmailDto(String host, Integer port, String security, String user, String from, List<String> to) {}

    @RegisterForReflection
    @JsonPropertyOrder({"format"})
    record WebhookDto(String format) {}

    /**
     * Nadjačanje noda kako je zapisano u datoteci: null polje nije nadjačano i prati globalni prag (GUI ga prikazuje
     * kao „globalno“).
     */
    public record NodeOverride(Integer cpu, Integer mem, Integer disk, Integer diskCritical,
            Integer cpuWindowMinutes) {}

    private MonitoringYaml() {}

    /** Nadjačanja po nodeu iz datoteke, bez spajanja s globalnim pragovima; neispravna ili nepostojeća daje prazno. */
    public static Map<String, NodeOverride> overrides(Optional<byte[]> yaml) {
        if (yaml.isEmpty() || yaml.get().length == 0) return Map.of();
        try {
            FileDto f = RepoYaml.readStrict(yaml.get(), FileDto.class,
                    com.fasterxml.jackson.databind.DeserializationFeature.ACCEPT_FLOAT_AS_INT);
            if (f == null || f.nodes() == null) return Map.of();
            Map<String, NodeOverride> out = new TreeMap<>();
            f.nodes().forEach((n, d) -> out.put(n, d == null ? new NodeOverride(null, null, null, null, null)
                    : new NodeOverride(d.cpu(), d.mem(), d.disk(), d.diskCritical(), d.cpuWindowMinutes())));
            return out;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** Sadržaj datoteke (ako postoji): neispravna daje zadane vrijednosti i grešku, nikad iznimku. */
    public static Loaded load(Optional<byte[]> yaml) {
        if (yaml.isEmpty()) return new Loaded(MonitoringConfig.defaults(), null);
        try {
            return new Loaded(parse(yaml.get()), null);
        } catch (MonitoringInvalidException e) {
            return new Loaded(MonitoringConfig.defaults(), e.getMessage());
        }
    }

    /** @throws MonitoringInvalidException datoteka nije ispravna */
    public static MonitoringConfig parse(byte[] yaml) {
        FileDto f;
        try {
            // postotak 75.5 nije tiho 75
            f = yaml.length == 0 ? null : RepoYaml.readStrict(yaml, FileDto.class,
                    com.fasterxml.jackson.databind.DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        } catch (UncheckedIOException e) {
            String msg = e.getCause() instanceof JsonProcessingException j ? j.getOriginalMessage() : e.getMessage();
            throw new MonitoringInvalidException("monitoring.yml nije ispravan YAML: " + msg);
        }
        if (f == null) return MonitoringConfig.defaults();
        Thresholds global = thresholds(f.thresholds(), Thresholds.DEFAULTS, "thresholds");
        Map<String, Thresholds> nodes = new TreeMap<>();
        if (f.nodes() != null) {
            for (Map.Entry<String, ThresholdsDto> e : f.nodes().entrySet()) {
                if (!ServiceName.isValid(e.getKey())) {
                    throw new MonitoringInvalidException("monitoring.yml: neispravno ime noda „" + shorten(e.getKey())
                            + "“");
                }
                nodes.put(e.getKey(), thresholds(e.getValue(), global, "nodes." + e.getKey()));
            }
        }
        return new MonitoringConfig(global, nodes, notifications(f.notifications()));
    }

    private static Thresholds thresholds(ThresholdsDto d, Thresholds base, String where) {
        if (d == null) return base;
        Thresholds t = new Thresholds(or(d.cpu(), base.cpu()), or(d.mem(), base.mem()), or(d.disk(), base.disk()),
                or(d.diskCritical(), base.diskCritical()), or(d.cpuWindowMinutes(), base.cpuWindowMinutes()));
        pct(t.cpu(), where + ".cpu");
        pct(t.mem(), where + ".mem");
        pct(t.disk(), where + ".disk");
        pct(t.diskCritical(), where + ".diskCritical");
        if (t.diskCritical() < t.disk()) {
            throw new MonitoringInvalidException("monitoring.yml: " + where + ".diskCritical (" + t.diskCritical()
                    + ") mora biti barem disk (" + t.disk() + ")");
        }
        if (t.cpuWindowMinutes() < 1 || t.cpuWindowMinutes() > 60) {
            throw new MonitoringInvalidException("monitoring.yml: " + where + ".cpuWindowMinutes mora biti 1–60");
        }
        return t;
    }

    private static void pct(int v, String where) {
        if (v < 1 || v > 100) {
            throw new MonitoringInvalidException("monitoring.yml: " + where + " mora biti postotak 1–100, a ne " + v);
        }
    }

    private static MonitoringConfig.Notify notifications(NotifyDto d) {
        MonitoringConfig.Notify def = MonitoringConfig.Notify.DEFAULTS;
        if (d == null) return def;
        String min = or(d.minSeverity(), def.minSeverity());
        if (!SEVERITIES.contains(min)) {
            throw new MonitoringInvalidException("monitoring.yml: notify.minSeverity mora biti error, warn ili off");
        }
        List<String> kinds = d.kinds() == null ? def.kinds() : d.kinds();
        list(kinds, "notify.kinds");
        for (String k : kinds) {
            if (k == null || !KIND.matcher(k).matches()) {
                throw new MonitoringInvalidException("monitoring.yml: neispravna vrsta u notify.kinds: „"
                        + shorten(k) + "“");
            }
        }
        int repeat = or(d.repeatHours(), def.repeatHours());
        if (repeat < 0 || repeat > MAX_REPEAT_HOURS) {
            throw new MonitoringInvalidException("monitoring.yml: notify.repeatHours mora biti 0–" + MAX_REPEAT_HOURS);
        }
        String format = d.webhook() == null ? def.webhook().format() : or(d.webhook().format(), "generic");
        if (!FORMATS.contains(format)) {
            throw new MonitoringInvalidException("monitoring.yml: notify.webhook.format mora biti generic ili text");
        }
        List<String> allow = d.allowHosts() == null ? List.of() : d.allowHosts();
        list(allow, "notify.allowHosts");
        for (String h : allow) {
            if (h == null || !HOST.matcher(h).matches()) {
                throw new MonitoringInvalidException("monitoring.yml: neispravan host u notify.allowHosts: „"
                        + shorten(h) + "“");
            }
        }
        return new MonitoringConfig.Notify(min, kinds, repeat, or(d.resolved(), def.resolved()), email(d.email()),
                new MonitoringConfig.Webhook(format), allow);
    }

    private static MonitoringConfig.Email email(EmailDto d) {
        if (d == null) return null;
        if (d.host() == null || !HOST.matcher(d.host()).matches()) {
            throw new MonitoringInvalidException("monitoring.yml: notify.email.host nije ispravan host");
        }
        int port = or(d.port(), 587);
        if (port < 1 || port > 65535) {
            throw new MonitoringInvalidException("monitoring.yml: notify.email.port mora biti 1–65535");
        }
        String security = or(d.security(), "starttls");
        if (!SECURITY.contains(security)) {
            throw new MonitoringInvalidException("monitoring.yml: notify.email.security mora biti starttls, tls ili "
                    + "none");
        }
        if (d.user() != null && !USER.matcher(d.user()).matches()) {
            throw new MonitoringInvalidException("monitoring.yml: notify.email.user ne smije imati razmake");
        }
        address(d.from(), "notify.email.from");
        if (d.to() == null || d.to().isEmpty()) {
            throw new MonitoringInvalidException("monitoring.yml: notify.email.to mora imati barem jednu adresu");
        }
        list(d.to(), "notify.email.to");
        d.to().forEach(a -> address(a, "notify.email.to"));
        return new MonitoringConfig.Email(d.host(), port, security, d.user(), d.from(), d.to());
    }

    private static void address(String a, String where) {
        if (a == null || !EMAIL.matcher(a).matches()) {
            throw new MonitoringInvalidException("monitoring.yml: " + where + " nije ispravna adresa e-pošte");
        }
    }

    private static void list(List<String> l, String where) {
        if (l.size() > MAX_LIST) {
            throw new MonitoringInvalidException("monitoring.yml: " + where + " ima više od " + MAX_LIST + " stavki");
        }
    }

    private static <T> T or(T v, T def) {
        return v == null ? def : v;
    }

    private static String shorten(String s) {
        if (s == null) return "";
        String clean = s.replaceAll("[^\\p{Print}]", "?");
        return clean.length() > 40 ? clean.substring(0, 40) + "…" : clean;
    }

    public static byte[] write(MonitoringConfig c) {
        Thresholds g = c.thresholds();
        Map<String, ThresholdsDto> nodes = new LinkedHashMap<>();
        new TreeMap<>(c.nodes()).forEach((node, t) -> {
            ThresholdsDto d = new ThresholdsDto(diff(t.cpu(), g.cpu()), diff(t.mem(), g.mem()),
                    diff(t.disk(), g.disk()), diff(t.diskCritical(), g.diskCritical()),
                    diff(t.cpuWindowMinutes(), g.cpuWindowMinutes()));
            // i nadjačanje jednako globalnom ostaje (node zadržava svoj unos ako se globalni prag promijeni)
            nodes.put(node, d);
        });
        MonitoringConfig.Notify n = c.notifications();
        MonitoringConfig.Email e = n.email();
        return RepoYaml.write(new FileDto(
                new ThresholdsDto(g.cpu(), g.mem(), g.disk(), g.diskCritical(), g.cpuWindowMinutes()),
                nodes.isEmpty() ? null : nodes,
                new NotifyDto(n.minSeverity(), n.kinds(), n.repeatHours(), n.resolved(),
                        e == null ? null : new EmailDto(e.host(), e.port(), e.security(), e.user(), e.from(), e.to()),
                        // zadani oblik (generic) se ne zapisuje: bez URL-a webhooka GUI ga ni ne šalje
                        n.webhook() == null || "generic".equals(n.webhook().format()) ? null
                                : new WebhookDto(n.webhook().format()),
                        n.allowHosts().isEmpty() ? null : n.allowHosts())));
    }

    /**
     * Kao {@link #write(MonitoringConfig)}, ali nadjačanja po nodeu su točno {@code overrides} (null polje se ne
     * zapisuje i prati globalni prag); {@code c.nodes()} se ne gleda.
     */
    public static byte[] write(MonitoringConfig c, Map<String, NodeOverride> overrides) {
        Map<String, Thresholds> none = Map.of();
        byte[] base = write(new MonitoringConfig(c.thresholds(), none, c.notifications()));
        if (overrides == null || overrides.isEmpty()) return base;
        FileDto f = RepoYaml.readStrict(base, FileDto.class);
        Map<String, ThresholdsDto> nodes = new LinkedHashMap<>();
        new TreeMap<>(overrides).forEach((node, o) -> nodes.put(node, o == null
                ? new ThresholdsDto(null, null, null, null, null)
                : new ThresholdsDto(o.cpu(), o.mem(), o.disk(), o.diskCritical(), o.cpuWindowMinutes())));
        return RepoYaml.write(new FileDto(f.thresholds(), nodes, f.notifications()));
    }

    private static Integer diff(int v, int global) {
        return v == global ? null : v;
    }
}
