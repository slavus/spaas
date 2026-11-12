package net.slavus.spaas.metrics;

import java.util.List;
import java.util.Map;

/**
 * {@code cluster/monitoring.yml}: pragovi (globalni i nadjačani po nodeu) i postavke obavijesti. Tajne (SMTP lozinka,
 * URL i tajna webhooka) nisu ovdje nego u {@code secrets/notify.age}.
 *
 * @param nodes pragovi po nodeu, već spojeni s globalnima (nadjačana su samo navedena polja)
 * @param notifications ključ {@code notify} u YAML-u (ime {@code notify} komponenta zapisa ne smije imati:
 *     {@link Object#notify()})
 */
public record MonitoringConfig(Thresholds thresholds, Map<String, Thresholds> nodes, Notify notifications) {

    public MonitoringConfig {
        thresholds = thresholds == null ? Thresholds.DEFAULTS : thresholds;
        nodes = nodes == null ? Map.of() : Map.copyOf(nodes);
        notifications = notifications == null ? Notify.DEFAULTS : notifications;
    }

    /**
     * Obavijesti: stavke težine barem {@code minSeverity} ({@code error}, {@code warn} ili {@code off}) i vrste
     * {@code kinds} bez obzira na težinu; podsjetnik nakon {@code repeatHours} (0 = bez njega), poruka i kad stavka
     * nestane ({@code resolved}); {@code allowHosts} su interni primatelji (zaobilaze provjeru javne adrese).
     */
    public record Notify(String minSeverity, List<String> kinds, int repeatHours, boolean resolved, Email email,
            Webhook webhook, List<String> allowHosts) {

        public Notify {
            kinds = kinds == null ? List.of() : List.copyOf(kinds);
            allowHosts = allowHosts == null ? List.of() : List.copyOf(allowHosts);
        }

        public static final Notify DEFAULTS = new Notify("error",
                List.of("node-cpu", "node-mem", "node-disk", "cert-expiring", "backup-late"), 24, true, null,
                new Webhook("generic"), List.of());
    }

    /** SMTP bez lozinke; {@code security}: {@code starttls}, {@code tls} ili {@code none}. */
    public record Email(String host, int port, String security, String user, String from, List<String> to) {

        public Email {
            to = to == null ? List.of() : List.copyOf(to);
        }
    }

    /** Oblik tijela webhooka: {@code generic} (JSON) ili {@code text}; URL je tajna. */
    public record Webhook(String format) {}

    public static MonitoringConfig defaults() {
        return new MonitoringConfig(Thresholds.DEFAULTS, Map.of(), Notify.DEFAULTS);
    }

    /** Pragovi noda: nadjačani ako ih ima, inače globalni. */
    public Thresholds forNode(String node) {
        return nodes.getOrDefault(node, thresholds);
    }
}
