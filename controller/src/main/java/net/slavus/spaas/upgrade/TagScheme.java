package net.slavus.spaas.upgrade;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Usporedba tagova imageova. Tag je {@code [v]broj(.broj){0,3}sufiks}; kandidat za
 * nadogradnju ima isti prefiks, istu preciznost i istu obitelj sufiksa (sufiks u kojem
 * su brojevi zamijenjeni s {@code #}), pa {@code 16-alpine} ne predlaže {@code 17-bookworm}. Iznimka: s pre-releasea
 * ({@code 2.0.0-rc1}) se nudi i konačno izdanje istih brojeva bez sufiksa ({@code 2.0.0}).
 */
public final class TagScheme {

    public enum Kind { PATCH, MINOR, MAJOR }

    public record Version(String prefix, List<Integer> numbers, String suffix, String family) {}

    public record Candidate(String tag, Kind kind) {}

    private static final int MAX_TAG = 128;
    private static final Pattern TAG = Pattern.compile("^(v?)(\\d{1,9}(?:\\.\\d{1,9}){0,3})(.*)$");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern WORD = Pattern.compile("[A-Za-z]+");
    /** Riječi (nizovi slova) sufiksa koje znače pre-release; {@code windowsservercore} i {@code devel} to nisu. */
    private static final Set<String> PRE_RELEASE =
            Set.of("rc", "beta", "alpha", "dev", "nightly", "snapshot", "preview", "edge");

    private TagScheme() {}

    public static Optional<Version> parse(String tag) {
        if (tag == null || tag.isEmpty() || tag.length() > MAX_TAG) return Optional.empty();
        Matcher m = TAG.matcher(tag);
        if (!m.matches()) return Optional.empty();
        String suffix = m.group(3);
        // "1234567890" bi prošao kao 123456789 + sufiks "0"; brojka odmah iza nije sufiks.
        if (!suffix.isEmpty() && Character.isDigit(suffix.charAt(0))) return Optional.empty();
        List<Integer> numbers = new ArrayList<>();
        for (String n : m.group(2).split("\\.")) numbers.add(Integer.parseInt(n));
        String family = DIGITS.matcher(suffix).replaceAll("#");
        return Optional.of(new Version(m.group(1), List.copyOf(numbers), suffix, family));
    }

    /** Noviji tagovi iste sheme, uzlazno (najnoviji zadnji). */
    public static List<Candidate> newer(String current, Collection<String> tags) {
        Optional<Version> cur = parse(current);
        if (cur.isEmpty() || tags == null) return List.of();
        Version c = cur.get();
        boolean curPre = isPreRelease(c.suffix());
        List<Version> found = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String t : new LinkedHashSet<>(tags)) {
            Optional<Version> pv = parse(t);
            if (pv.isEmpty()) continue;
            Version v = pv.get();
            if (!v.prefix().equals(c.prefix())) continue;
            if (v.numbers().size() != c.numbers().size()) continue;
            if (curPre && isGaOf(v, c)) {
                // s 2.0.0-rc1 na 2.0.0: isti brojevi, bez sufiksa
                found.add(v);
                names.add(t);
                continue;
            }
            if (!v.family().equals(c.family())) continue;
            if (!curPre && isPreRelease(v.suffix())) continue;
            if (compare(v, c) <= 0) continue;
            found.add(v);
            names.add(t);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) order.add(i);
        order.sort(Comparator.comparing(found::get, TagScheme::compareCandidates));
        List<Candidate> out = new ArrayList<>();
        for (int i : order) out.add(new Candidate(names.get(i), kind(c, found.get(i))));
        return List.copyOf(out);
    }

    /** Glavna verzija (prvi broj) taga, npr. {@code 15.4-bookworm} → 15. */
    public static Optional<Integer> major(String tag) {
        return parse(tag).map(v -> v.numbers().getFirst());
    }

    private static boolean isPreRelease(String suffix) {
        Matcher m = WORD.matcher(suffix);
        while (m.find()) {
            if (PRE_RELEASE.contains(m.group().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /** Konačno izdanje pre-releasea {@code pre}: isti prefiks i brojevi, prazan sufiks. */
    private static boolean isGaOf(Version v, Version pre) {
        return v.suffix().isEmpty() && v.numbers().equals(pre.numbers());
    }

    /** Kao {@link #compare}, ali GA istih brojeva dolazi nakon njihovih pre-releasea. */
    private static int compareCandidates(Version a, Version b) {
        int r = compareLists(a.numbers().stream().map(Integer::longValue).toList(),
                b.numbers().stream().map(Integer::longValue).toList());
        if (r != 0) return r;
        boolean aGa = a.suffix().isEmpty();
        boolean bGa = b.suffix().isEmpty();
        if (aGa != bGa) return aGa ? 1 : -1;
        return compare(a, b);
    }

    private static Kind kind(Version from, Version to) {
        if (!from.numbers().get(0).equals(to.numbers().get(0))) return Kind.MAJOR;
        if (from.numbers().size() > 1 && !from.numbers().get(1).equals(to.numbers().get(1))) return Kind.MINOR;
        return Kind.PATCH;
    }

    private static int compare(Version a, Version b) {
        int r = compareLists(a.numbers().stream().map(Integer::longValue).toList(),
                b.numbers().stream().map(Integer::longValue).toList());
        if (r != 0) return r;
        return compareLists(suffixNumbers(a.suffix()), suffixNumbers(b.suffix()));
    }

    private static List<Long> suffixNumbers(String suffix) {
        List<Long> out = new ArrayList<>();
        Matcher m = DIGITS.matcher(suffix);
        while (m.find()) {
            String d = m.group();
            // Dug niz znamenki (npr. datum s vremenom) se uspoređuje do 18 znamenki.
            out.add(Long.parseLong(d.length() > 18 ? d.substring(0, 18) : d));
        }
        return out;
    }

    private static int compareLists(List<Long> a, List<Long> b) {
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int r = Long.compare(a.get(i), b.get(i));
            if (r != 0) return r;
        }
        return Integer.compare(a.size(), b.size());
    }
}
