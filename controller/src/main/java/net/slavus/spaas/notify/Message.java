package net.slavus.spaas.notify;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.attention.AttentionItem;

/**
 * Zbirna obavijest jedne procjene za jedan kanal.
 *
 * @param event {@value #OPEN}, {@value #ESCALATED} (poslana stavka je postala teža), {@value #REMINDER},
 *     {@value #RESOLVED} ili {@value #TEST}; za zbirnu poruku s više vrsta promjena najvažnija ({@code open}, pa
 *     {@code escalated}, {@code reminder}, {@code resolved})
 * @param itemEvents ključ stavke → {@code open}, {@code escalated}, {@code reminder} ili {@code resolved}; stavka
 *     koje nema ima
 *     {@code event} poruke
 */
public record Message(String cluster, String event, List<AttentionItem> items, Instant sentAt,
        Map<String, String> itemEvents) {

    public static final String OPEN = "open";
    public static final String ESCALATED = "escalated";
    public static final String REMINDER = "reminder";
    public static final String RESOLVED = "resolved";
    public static final String TEST = "test";
    /** Najviše redaka stavki u tekstu (e-mail, webhook {@code text}); ostatak je „… i još N“. */
    static final int MAX_LINES = 100;

    public Message {
        items = items == null ? List.of() : List.copyOf(items);
        itemEvents = itemEvents == null ? Map.of() : Map.copyOf(itemEvents);
    }

    public Message(String cluster, String event, List<AttentionItem> items, Instant sentAt) {
        this(cluster, event, items, sentAt, Map.of());
    }

    /** Događaj stavke u ovoj poruci. */
    public String eventOf(AttentionItem i) {
        return itemEvents.getOrDefault(i.key(), event);
    }

    /** Naslov e-maila: {@code [spaas {klaster}] 3 stavke trebaju pažnju}, {@code … riješeno: 2 stavke}. */
    public String subject() {
        String prefix = "[spaas " + oneLine(cluster == null || cluster.isBlank() ? "klaster" : cluster) + "] ";
        if (TEST.equals(event)) return prefix + "probna obavijest";
        long resolved = items.stream().filter(i -> RESOLVED.equals(eventOf(i))).count();
        long active = items.size() - resolved;
        if (active == 0) return prefix + "riješeno: " + items(resolved);
        String needs = plural(active, "treba", "trebaju", "treba");
        return prefix + items(active) + " " + needs + " pažnju" + (resolved > 0 ? ", riješeno: " + items(resolved) : "");
    }

    /**
     * Tijelo kao običan tekst, jedna stavka po retku: {@code {težina} {subjekt}: {poruka}} (riješena:
     * {@code riješeno {subjekt}: {poruka}}), uz poveznicu na GUI kad je poznata.
     */
    public String text(String guiUrl) {
        StringBuilder b = new StringBuilder();
        if (TEST.equals(event)) {
            b.append("Probna obavijest iz spaas-a: kanal radi.\n");
        }
        int n = 0;
        for (AttentionItem i : items) {
            if (n++ == MAX_LINES) {
                b.append("… i još ").append(items(items.size() - MAX_LINES)).append('\n');
                break;
            }
            String head = RESOLVED.equals(eventOf(i)) ? "riješeno" : i.severity();
            String subject = i.subject() == null || i.subject().isBlank() ? "klaster" : i.subject();
            b.append(oneLine(head)).append(' ').append(oneLine(subject)).append(": ").append(oneLine(i.message()))
                    .append('\n');
        }
        if (guiUrl != null) {
            b.append('\n').append(guiUrl).append('\n');
        }
        return b.toString();
    }

    /** Stavke u retku (bez novog reda iz poruke izvora). */
    static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("[\\r\\n\\t\\u0000-\\u001f\\u007f\\u2028\\u2029]+", " ").strip();
    }

    static String items(long n) {
        return n + " " + plural(n, "stavka", "stavke", "stavki");
    }

    /** Hrvatska množina: 1/21 → one, 2–4/22–24 → few, ostalo → many (11–14 → many). */
    static String plural(long n, String one, String few, String many) {
        long mod10 = n % 10;
        long mod100 = n % 100;
        if (mod10 == 1 && mod100 != 11) return one;
        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return few;
        return many;
    }

    /** Za zbirnu poruku: najvažniji događaj među stavkama. */
    static String strongest(List<String> events) {
        return java.util.stream.Stream.of(OPEN, ESCALATED, REMINDER, RESOLVED).filter(events::contains).findFirst()
                .orElse(OPEN);
    }
}
