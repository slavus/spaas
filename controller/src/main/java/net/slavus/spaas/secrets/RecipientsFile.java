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

    public static byte[] write(List<Entry> entries) {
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
