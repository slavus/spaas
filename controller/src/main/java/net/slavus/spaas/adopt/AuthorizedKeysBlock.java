package net.slavus.spaas.adopt;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.provision.BootstrapRenderer;

/**
 * Blok spaas u {@code /root/.ssh/authorized_keys} preuzetog servera, u istom obliku kao korak KEYS skripte
 * ({@link BootstrapRenderer#authorizedKeysBlock}). Tuđe linije se nikad ne brišu: ni pri dodavanju ni pri povratku.
 */
public final class AuthorizedKeysBlock {

    public static final String PATH = "/root/.ssh/authorized_keys";

    /** Novi sadržaj; {@code kept}: retci starog bloka spaas koji nisu ključevi klastera (premješteni ispred bloka). */
    public record Merge(String content, List<String> kept) {}

    private AuthorizedKeysBlock() {}

    /**
     * Bez bloka se blok dodaje na kraj, a postojeći se zamjenjuje na mjestu. Retci starog bloka koji nisu među
     * {@code keys} premještaju se odmah ispred bloka. Neispravan blok (nezatvoren, ponovljen, obrnut) baca iznimku.
     */
    public static Merge merge(String current, List<String> keys) {
        return merge(current, keys, List.of());
    }

    /**
     * Kao {@link #merge(String, List)}, ali retci starog bloka koji su ključevi iz {@code dropped} (uklonjeni ili
     * zamijenjeni ključevi klastera; uspoređuje se tip i ključ, bez komentara) se brišu umjesto da se premjeste. Retci
     * izvan bloka se nikad ne diraju, ni kad su jednaki uklonjenom ključu.
     */
    public static Merge merge(String current, List<String> keys, Collection<String> dropped) {
        Set<String> gone = dropped.stream().map(AuthorizedKeysBlock::identity).collect(Collectors.toSet());
        String block = BootstrapRenderer.authorizedKeysBlock(keys);
        if (current == null || current.isEmpty()) return new Merge(block, List.of());
        List<String> lines = current.lines().toList();
        int[] b = bounds(lines);
        if (b == null) {
            return new Merge(current + (current.endsWith("\n") ? "" : "\n") + block, List.of());
        }
        List<String> kept = new ArrayList<>();
        for (String l : lines.subList(b[0] + 1, b[1])) {
            if (!l.isBlank() && !l.startsWith("#") && !keys.contains(l.strip()) && !gone.contains(identity(l))) {
                kept.add(l);
            }
        }
        StringBuilder s = new StringBuilder();
        for (String l : lines.subList(0, b[0])) s.append(l).append('\n');
        for (String l : kept) s.append(l).append('\n');
        s.append(block);
        for (String l : lines.subList(b[1] + 1, lines.size())) s.append(l).append('\n');
        return new Merge(s.toString(), List.copyOf(kept));
    }

    /**
     * Povratak samo bloka: blok spaas iz {@code current} zamjenjuje se blokom iz {@code original} (ili se miče ako ga
     * izvorno nije bilo), a retci {@code kept} koje je {@link #merge} premjestio ispred bloka vraćaju se u njega.
     * Sve ostale linije (i ključevi dodani nakon koraka) ostaju. Bez bloka u {@code current} ne mijenja ništa.
     */
    public static String revert(String current, String original, List<String> kept) {
        List<String> lines = current.lines().toList();
        int[] b = bounds(lines);
        if (b == null) return current;
        List<String> before = new ArrayList<>(lines.subList(0, b[0]));
        for (int i = kept.size() - 1; i >= 0; i--) {
            if (!before.isEmpty() && before.get(before.size() - 1).equals(kept.get(i))) {
                before.remove(before.size() - 1);
            }
        }
        List<String> originalBlock = List.of();
        if (original != null) {
            List<String> o = original.lines().toList();
            int[] ob = bounds(o);
            if (ob != null) originalBlock = o.subList(ob[0], ob[1] + 1);
        }
        StringBuilder s = new StringBuilder();
        for (String l : before) s.append(l).append('\n');
        for (String l : originalBlock) s.append(l).append('\n');
        for (String l : lines.subList(b[1] + 1, lines.size())) s.append(l).append('\n');
        return s.toString();
    }

    /** Tip i ključ retka, bez komentara. */
    private static String identity(String line) {
        String[] t = line.strip().split("\\s+");
        return t.length < 2 ? line.strip() : t[0] + " " + t[1];
    }

    /** Retci početne i završne oznake; null bez bloka; neispravan blok baca iznimku. */
    private static int[] bounds(List<String> lines) {
        long starts = lines.stream().filter(BootstrapRenderer.KEYS_BEGIN::equals).count();
        long ends = lines.stream().filter(BootstrapRenderer.KEYS_END::equals).count();
        if (starts == 0 && ends == 0) return null;
        int begin = lines.indexOf(BootstrapRenderer.KEYS_BEGIN);
        int end = lines.indexOf(BootstrapRenderer.KEYS_END);
        if (starts != 1 || ends != 1 || begin > end) {
            throw new IllegalStateException(PATH + " ima neispravan spaas blok (oznake '" + BootstrapRenderer.KEYS_BEGIN
                    + "' i '" + BootstrapRenderer.KEYS_END + "'); popravi ga ručno, ništa nije promijenjeno");
        }
        return new int[] {begin, end};
    }
}
