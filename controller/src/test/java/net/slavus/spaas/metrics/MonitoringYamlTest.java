package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MonitoringYamlTest {

    static final String FULL = """
            thresholds: { cpu: 80, mem: 70, disk: 75, diskCritical: 90, cpuWindowMinutes: 10 }
            nodes: { backup01: { disk: 90 } }
            notify:
              minSeverity: warn
              kinds: [node-cpu, cert-expiring]
              repeatHours: 0
              resolved: false
              email: { host: smtp.example.hr, port: 587, security: starttls, user: spaas, from: spaas@example.hr, to: [ops@example.hr] }
              webhook: { format: text }
              allowHosts: [hooks.lan]
            """;

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void missingFileGivesDefaults() {
        MonitoringYaml.Loaded l = MonitoringYaml.load(Optional.empty());
        assertEquals(MonitoringConfig.defaults(), l.config());
        assertNull(l.error());
        assertEquals(new Thresholds(75, 75, 75, 90, 5), l.config().forNode("bilo-koji"));
        assertEquals("error", l.config().notifications().minSeverity());
        // prazna datoteka je isto što i bez datoteke
        assertEquals(MonitoringConfig.defaults(), MonitoringYaml.parse(new byte[0]));
    }

    @Test
    void invalidFileGivesDefaultsAndAttention() {
        MonitoringYaml.Loaded l = MonitoringYaml.load(Optional.of(utf8("thresholds: { cpu: 150 }\n")));
        assertEquals(MonitoringConfig.defaults(), l.config());
        assertNotNull(l.error());
        assertTrue(l.error().contains("cpu"), l.error());

        MonitoringYaml.Loaded broken = MonitoringYaml.load(Optional.of(utf8("thresholds: [nije, mapa\n")));
        assertEquals(MonitoringConfig.defaults(), broken.config());
        assertNotNull(broken.error());
        // nepoznat ključ (tipfeler) nije tiho zanemaren
        assertNotNull(MonitoringYaml.load(Optional.of(utf8("tresholds: { cpu: 80 }\n"))).error());
    }

    @Test
    void nodeOverride() {
        MonitoringConfig c = MonitoringYaml.parse(utf8(FULL));
        assertEquals(new Thresholds(80, 70, 75, 90, 10), c.thresholds());
        // nadjačan je samo disk; ostalo je globalno (diskCritical mora ostati >= disk)
        assertEquals(new Thresholds(80, 70, 90, 90, 10), c.forNode("backup01"));
        assertEquals(c.thresholds(), c.forNode("web01"));
        assertEquals(new MonitoringConfig.Email("smtp.example.hr", 587, "starttls", "spaas", "spaas@example.hr",
                List.of("ops@example.hr")), c.notifications().email());
        assertEquals("text", c.notifications().webhook().format());
        assertEquals(List.of("hooks.lan"), c.notifications().allowHosts());
        assertEquals(0, c.notifications().repeatHours());
    }

    @Test
    void diskCriticalBelowDiskRejected() {
        MonitoringInvalidException e = assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("thresholds: { disk: 80, diskCritical: 70 }\n")));
        assertTrue(e.getMessage().contains("diskCritical"), e.getMessage());
        // i nadjačanje noda koje digne disk iznad globalnog diskCritical
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("nodes: { n1: { disk: 95 } }\n")));
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(utf8("thresholds: { mem: 0 }\n")));
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("notify: { minSeverity: sve }\n")));
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("notify: { email: { host: smtp.x.hr, security: ssl, from: a@x.hr, to: [b@x.hr] } }\n")));
        // zaglavlje e-maila se ne smije moći ubaciti kroz adresu
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("notify: { email: { host: smtp.x.hr, from: \"a@x.hr\\r\\nBcc: c@x.hr\", to: [b@x.hr] } }\n")));
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("nodes: { \"../x\": { disk: 80 } }\n")));
    }

    @Test
    void fractionalPercentRejected() {
        MonitoringInvalidException e = assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("thresholds: { cpu: 75.5 }\n")));
        assertNotNull(e.getMessage());
        assertThrows(MonitoringInvalidException.class, () -> MonitoringYaml.parse(
                utf8("nodes: { n1: { disk: 80.9 } }\n")));
    }

    @Test
    void overrideEqualToGlobalIsKeptAndNullsAreDefaults() {
        MonitoringConfig c = MonitoringYaml.parse(utf8("nodes: { web01: { disk: 75 } }\n"));
        String text = new String(MonitoringYaml.write(c), StandardCharsets.UTF_8);
        assertTrue(text.contains("web01:"), text);
        assertEquals(c, MonitoringYaml.parse(utf8(text)));
        MonitoringConfig empty = new MonitoringConfig(null, null, null);
        assertEquals(MonitoringConfig.defaults(), empty);
        assertEquals(MonitoringConfig.defaults(), MonitoringYaml.parse(MonitoringYaml.write(empty)));
    }

    @Test
    void writeIsStable() {
        MonitoringConfig c = MonitoringYaml.parse(utf8(FULL));
        byte[] once = MonitoringYaml.write(c);
        assertEquals(c, MonitoringYaml.parse(once));
        assertArrayEquals(once, MonitoringYaml.write(MonitoringYaml.parse(once)));
        String text = new String(once, StandardCharsets.UTF_8);
        // redoslijed: pragovi, nodeovi, obavijesti; nodeovi samo s nadjačanim poljima
        assertTrue(text.indexOf("thresholds:") < text.indexOf("nodes:"), text);
        assertTrue(text.indexOf("nodes:") < text.indexOf("notify:"), text);
        assertTrue(text.contains("backup01:\n    disk: 90\n"), text);
        // nodeovi po imenu, neovisno o redoslijedu u mapi
        MonitoringConfig two = new MonitoringConfig(c.thresholds(), Map.of("zz", new Thresholds(80, 70, 80, 90, 10),
                "aa", new Thresholds(80, 70, 80, 90, 10)), c.notifications());
        String t2 = new String(MonitoringYaml.write(two), StandardCharsets.UTF_8);
        assertTrue(t2.indexOf("aa:") < t2.indexOf("zz:"), t2);
        assertEquals(MonitoringConfig.defaults(), MonitoringYaml.parse(MonitoringYaml.write(
                MonitoringConfig.defaults())));
    }

    @Test
    void defaultWebhookFormatNotWritten() {
        String y = new String(MonitoringYaml.write(MonitoringConfig.defaults()), java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertFalse(y.contains("webhook"), y);
        MonitoringConfig text = new MonitoringConfig(Thresholds.DEFAULTS, java.util.Map.of(),
                new MonitoringConfig.Notify("error", java.util.List.of(), 24, true, null,
                        new MonitoringConfig.Webhook("text"), java.util.List.of()));
        String t = new String(MonitoringYaml.write(text), java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertTrue(t.contains("format: text"), t);
        // čitanje bez ključa daje zadani oblik
        org.junit.jupiter.api.Assertions.assertEquals("generic",
                MonitoringYaml.parse(y.getBytes(java.nio.charset.StandardCharsets.UTF_8)).notifications().webhook()
                        .format());
    }
}
