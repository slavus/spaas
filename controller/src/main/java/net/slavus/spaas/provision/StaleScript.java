package net.slavus.spaas.provision;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Zastarjela skripta noda: {@code bootstrap/<n>.sh} koja nije iscrtana iznova nakon promjene ključeva klastera.
 *
 * <p>Kad promjena ključeva ne može iscrtati skriptu nekog noda ({@link ClusterKeys}), isti commit u
 * {@code nodes/<n>.yml} upisuje {@value #FIELD}{@code : <razlog>}, jer stara skripta i dalje ima stari blok ključeva (i
 * opozvani ključ). Oznaku miče svako uspješno iscrtavanje skripte noda (promjena profila, ključeva, priprema,
 * ojačavanje).
 *
 * <p>Skripta iz gita ne smije na node ({@code --check}, ponovna primjena, čarobnjak) ako je node označen ili ako blok
 * ključeva skripte ({@code AUTHORIZED_KEYS_B64}) sadrži opozvani ključ (i bez oznake, npr. skripta vraćena revertom):
 * {@link #problem} daje razlog, a {@link NodeAttention} ga pokazuje kao {@code script-stale}.
 */
public final class StaleScript {

    /** Polje u {@code nodes/<n>.yml}. */
    public static final String FIELD = "scriptStale";
    /** Početak poruke greške i stavke pažnje. */
    public static final String MESSAGE = "skripta noda nije regenerirana nakon promjene ključeva";

    private static final Pattern KEYS_VAR = Pattern.compile("(?m)^AUTHORIZED_KEYS_B64='([A-Za-z0-9+/=]*)'$");

    private StaleScript() {}

    /** Retci bloka ključeva skripte čiji je otisak u {@code revoked}. */
    public static List<String> revokedKeys(byte[] script, Set<String> revoked) {
        List<String> out = new ArrayList<>();
        if (script == null || revoked.isEmpty()) return out;
        Matcher m = KEYS_VAR.matcher(new String(script, StandardCharsets.UTF_8));
        while (m.find()) {
            String block;
            try {
                block = new String(Base64.getDecoder().decode(m.group(1)), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (String line : block.split("\n")) {
                String fp = ClusterKeys.fingerprintOrNull(line);
                if (fp != null && revoked.contains(fp)) out.add(line.strip());
            }
        }
        return out;
    }

    /**
     * Zašto skripta {@code script} noda {@code node} ne smije na node: oznaka {@value #FIELD} ili opozvani ključ u
     * bloku. Prazno ako smije.
     */
    public static Optional<String> problem(NodeConfig node, byte[] script, Set<String> revoked) {
        if (node != null && node.scriptStale() != null) {
            return Optional.of(MESSAGE + " (" + node.scriptStale() + ")");
        }
        List<String> keys = revokedKeys(script, revoked);
        if (!keys.isEmpty()) {
            return Optional.of(MESSAGE + " (blok ključeva sadrži opozvani ključ: " + keys.stream()
                    .map(k -> k.substring(k.lastIndexOf(' ') + 1)).toList() + ")");
        }
        return Optional.empty();
    }

    /**
     * Baca ako skripta ne smije na node; poruka kaže kako dalje.
     *
     * @throws IllegalArgumentException s razlogom iz {@link #problem}
     */
    public static void require(String name, NodeConfig node, byte[] script, Set<String> revoked) {
        problem(node, script, revoked).ifPresent(p -> {
            throw new IllegalArgumentException("Skripta " + RepoPaths.bootstrapScript(name)
                    + " se ne šalje na node: " + p + ". Ispravi uzrok (npr. profil ili distribuciju noda) i "
                    + "spremi profile noda da se skripta iscrta iznova");
        });
    }

    /**
     * Postavlja ({@code reason} nije null) ili miče oznaku u {@code nodes/<node>.yml} unutar {@code writes}: polazi od
     * verzije iz {@code writes} ako je ondje, inače iz gita. Ostala polja ostaju. Zovi unutar RepoLocka.
     */
    public static void mark(GitStore git, Map<String, byte[]> writes, String node, String reason) {
        String path = RepoPaths.nodeYml(node);
        byte[] current = writes.containsKey(path) ? writes.get(path) : git.read(path).orElse(null);
        if (current == null) return;
        ObjectNode yml = RepoYaml.read(current, ObjectNode.class);
        if (reason == null) {
            if (!yml.has(FIELD)) return;
            yml.remove(FIELD);
        } else {
            if (yml.has(FIELD) && reason.equals(yml.get(FIELD).asText())) return;
            yml.put(FIELD, reason);
        }
        writes.put(path, RepoYaml.write(yml));
    }
}
