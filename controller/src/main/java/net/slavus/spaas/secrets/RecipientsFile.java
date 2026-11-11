package net.slavus.spaas.secrets;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.repo.GitStore;

/**
 * {@code cluster/recipients.txt} s oznakama: komentar u retku iznad primatelja je {@code # cluster} ili
 * {@code # recovery: <oznaka>}. Stari format (bez takvih komentara, kako ga piše {@code spaas init}): prvi primatelj je
 * ključ klastera, ostali su recovery ključevi s oznakom {@code recovery N}. {@link Recipients#read} i dalje vraća samo
 * primatelje, pa šifriranje ne ovisi o oznakama.
 */
public final class RecipientsFile {

    public enum Kind { CLUSTER, RECOVERY }

    public record Entry(String label, String recipient, Kind kind) {}

    static final String CLUSTER_COMMENT = "# cluster";
    static final String RECOVERY_PREFIX = "# recovery:";
    static final String CLUSTER_LABEL = "cluster";
    /** Sažetak primatelja zadnjeg ponovnog šifriranja svih {@code *.age} ({@link #fingerprint}). */
    public static final String MARKER = "cluster/recipients.reencrypted";

    private RecipientsFile() {}

    public static List<Entry> parse(byte[] bytes) {
        List<Entry> out = new ArrayList<>();
        // oznaka iz komentara u retku neposredno iznad primatelja
        Entry pending = null;
        boolean clusterSeen = false;
        int recovery = 0;
        for (String raw : new String(bytes, StandardCharsets.UTF_8).lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) {
                pending = null;
                continue;
            }
            if (line.startsWith("#")) {
                pending = label(line);
                continue;
            }
            Kind kind;
            String label;
            if (pending != null) {
                kind = pending.kind();
                label = pending.label();
            } else {
                kind = clusterSeen ? Kind.RECOVERY : Kind.CLUSTER;
                label = null;
            }
            if (kind == Kind.CLUSTER) {
                if (clusterSeen) {
                    // dva ključa klastera: nejasno koji kontroler ima; ni šifriranje ni oporavak ne smiju pogađati
                    throw new IllegalArgumentException("U " + Recipients.PATH + " je više od jednog # cluster");
                }
                clusterSeen = true;
                label = CLUSTER_LABEL;
            } else {
                recovery++;
                if (label == null || label.isEmpty()) label = "recovery " + recovery;
            }
            out.add(new Entry(label, line, kind));
            pending = null;
        }
        return out;
    }

    /** Samo primatelji, redom (bez oznaka i komentara). */
    public static List<String> recipients(byte[] bytes) {
        return parse(bytes).stream().map(Entry::recipient).toList();
    }

    /** Primatelji s oznakama s HEAD-a; prazno ako datoteke nema. */
    public static List<Entry> read(GitStore git) {
        Optional<byte[]> bytes = git.read(Recipients.PATH);
        return bytes.map(RecipientsFile::parse).orElse(List.of());
    }

    /** Upis s oznakama; mora biti točno jedan {@link Kind#CLUSTER}. */
    public static byte[] write(List<Entry> entries) {
        if (entries.stream().filter(e -> e.kind() == Kind.CLUSTER).count() != 1) {
            throw new IllegalArgumentException("Mora biti točno jedan primatelj klastera");
        }
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            String recipient = e.recipient();
            if (recipient == null || recipient.isBlank() || !recipient.strip().equals(recipient)
                    || recipient.chars().anyMatch(Character::isWhitespace) || recipient.startsWith("#")) {
                throw new IllegalArgumentException("Neispravan age primatelj");
            }
            if (e.kind() == Kind.CLUSTER) {
                sb.append(CLUSTER_COMMENT).append('\n');
            } else {
                String label = e.label() == null ? "" : e.label().strip();
                if (label.chars().anyMatch(c -> c == '\n' || c == '\r' || Character.isISOControl(c))) {
                    throw new IllegalArgumentException("Oznaka primatelja ne smije imati prijelaz retka");
                }
                sb.append(RECOVERY_PREFIX).append(label.isEmpty() ? "" : " " + label).append('\n');
            }
            sb.append(recipient).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Primatelj ključa klastera ({@code # cluster}); greška ako ga nema. */
    public static String cluster(List<Entry> entries) {
        return entries.stream().filter(e -> e.kind() == Kind.CLUSTER).map(Entry::recipient).findFirst()
                .orElseThrow(() -> new IllegalStateException("U " + Recipients.PATH + " nema primatelja klastera"));
    }

    /**
     * Sažetak skupa primatelja (redoslijed i oznake nisu bitni): {@code sha256:<hex>}. Ponovno šifriranje svih
     * {@code *.age} ({@code ReencryptService}) ga upisuje u {@link #MARKER}; pregled tajni po njemu zna jesu li sve
     * datoteke šifrirane za trenutne primatelje (broj stanza ne vidi zamijenjen recovery ključ).
     */
    public static String fingerprint(List<String> recipients) {
        String joined = String.join("\n", recipients.stream().sorted().distinct().toList());
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(joined.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Komentar koji je oznaka, ili null. */
    private static Entry label(String comment) {
        if (comment.equals(CLUSTER_COMMENT)) {
            return new Entry(CLUSTER_LABEL, null, Kind.CLUSTER);
        }
        if (comment.startsWith(RECOVERY_PREFIX)) {
            return new Entry(comment.substring(RECOVERY_PREFIX.length()).strip(), null, Kind.RECOVERY);
        }
        return null;
    }
}
