package net.slavus.spaas.caddy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Blokovi na vrhu Caddyfilea (ručni dio iza {@link CaddyfileRenderer#MARKER}, datoteke iz {@code caddy/conf/}):
 * globalne opcije, snippeti {@code (ime)} i imenovane rute {@code &(ime)}, stranice s adresama, {@code import} linije
 * i komentari. Tekst se nikad ne preformatira: blok je točan raspon linija (sa završecima {@code \n} ili
 * {@code \r\n}), a izmjena jednog bloka ostavlja ostatak bajt po bajt.
 *
 * <p>Tokeni prema https://caddyserver.com/docs/caddyfile/concepts: odvaja ih razmak, {@code "…"} (s {@code \"}) i
 * {@code `…`} na početku tokena mogu ići kroz više linija i završavaju token (navodnik usred tokena je običan znak,
 * kao u Caddyjevom lexeru), {@code #} na početku tokena započinje komentar do kraja linije, {@code \}
 * izvan navodnika štiti sljedeći znak, a heredoc {@code <<OZNAKA} traje do linije koja (uz uvlaku) počinje oznakom,
 * iza koje mogu doći još argumenti. Blok otvara samostalni token {@code {}, a zatvara {@code }}; placeholderi
 * ({@code {$VAR}}, {@code {env.X}}) su obični tokeni.
 */
public final class CaddyfileBlocks {

    public enum Kind { GLOBAL, SNIPPET, SITE, IMPORT, COMMENT, OTHER }

    /**
     * Linije su 1-based i uključive; {@code headerEndLine} je linija s tokenom {@code {} (za blok bez zagrada jednaka
     * {@code endLine}). {@code addresses}: adrese stranice ili ime snippeta, prazno za ostale vrste.
     */
    public record Block(Kind kind, List<String> addresses, String text, int startLine, int endLine,
            int headerEndLine) {}

    /** Token s linijom početka i kraja (navodnici i heredoc mogu ići kroz više linija). */
    record Token(String text, int line, int endLine) {
        boolean is(String s) {
            return text.equals(s);
        }
    }

    private CaddyfileBlocks() {}

    // ---------------------------------------------------------------- ručni dio

    /** Tekst iza linije koja je točno oznaka (LF ili CRLF); bez oznake cijela datoteka; prazno za null. */
    public static String manualPart(byte[] caddyfile) {
        if (caddyfile == null || CaddyfileRenderer.isExternal(caddyfile)) return "";
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        int at = markerLine(text);
        return at < 0 ? text : text.substring(lineEnd(text, at));
    }

    /** Generirani dio do linije s oznakom (bez nje); prazno kad oznake nema. */
    public static String generatedPart(byte[] caddyfile) {
        if (caddyfile == null) return "";
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        int at = markerLine(text);
        return at < 0 ? "" : text.substring(0, at);
    }

    /** {@code existing} za {@link CaddyfileRenderer#render} s danim ručnim dijelom. */
    public static byte[] withManual(String manual) {
        return (CaddyfileRenderer.MARKER + "\n" + manual).getBytes(StandardCharsets.UTF_8);
    }

    /** Broj linija prije prve linije ručnog dijela (generirani dio s oznakom); 0 bez oznake. */
    public static int manualOffset(byte[] caddyfile) {
        if (caddyfile == null) return 0;
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        int at = markerLine(text);
        if (at < 0) return 0;
        int lines = 1;
        for (int i = 0; i < at; i++) if (text.charAt(i) == '\n') lines++;
        return lines;
    }

    private static int markerLine(String text) {
        int from = 0;
        while (from <= text.length()) {
            int end = text.indexOf('\n', from);
            int to = end < 0 ? text.length() : end;
            String line = text.substring(from, to);
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.equals(CaddyfileRenderer.MARKER)) return from;
            if (end < 0) return -1;
            from = end + 1;
        }
        return -1;
    }

    private static int lineEnd(String text, int from) {
        int nl = text.indexOf('\n', from);
        return nl < 0 ? text.length() : nl + 1;
    }

    // ---------------------------------------------------------------- blokovi

    /**
     * Blokovi redom; prazne linije nisu ni u jednom bloku.
     *
     * @throws IllegalArgumentException nezatvoren blok, navodnik ili heredoc, ili višak {@code }} (poruka s linijom)
     */
    public static List<Block> parse(String text) {
        List<String> lines = splitLines(text);
        List<Token> toks = new ArrayList<>();
        boolean[] comment = new boolean[lines.size() + 2];
        boolean[] covered = new boolean[lines.size() + 2];
        lex(text, toks, comment);
        for (Token t : toks) {
            for (int l = t.line(); l <= t.endLine(); l++) covered[l] = true;
        }
        List<Block> out = new ArrayList<>();
        int k = 0;
        int nextLine = 1;
        while (k <= toks.size()) {
            int upTo = k < toks.size() ? toks.get(k).line() - 1 : lines.size();
            comments(lines, comment, covered, nextLine, upTo, out);
            if (k == toks.size()) break;
            int start = toks.get(k).line();
            List<String> header = new ArrayList<>();
            int end;
            int headerEnd;
            boolean braces = false;
            while (true) {
                Token t = toks.get(k);
                if (t.is("{")) {
                    int depth = 0;
                    int m = k;
                    for (; m < toks.size(); m++) {
                        if (toks.get(m).is("{")) depth++;
                        else if (toks.get(m).is("}") && --depth == 0) break;
                    }
                    if (m == toks.size()) {
                        throw new IllegalArgumentException("linija " + start + ": blok nije zatvoren (nedostaje })");
                    }
                    headerEnd = t.line();
                    end = toks.get(m).endLine();
                    k = m + 1;
                    braces = true;
                    break;
                }
                if (t.is("}")) {
                    throw new IllegalArgumentException("linija " + t.line() + ": } bez otvorenog bloka");
                }
                header.add(t.text());
                k++;
                boolean lastOnLine = k == toks.size() || toks.get(k).line() > t.endLine();
                if (lastOnLine && !(t.text().endsWith(",") && k < toks.size())) {
                    end = t.endLine();
                    headerEnd = end;
                    break;
                }
            }
            if (k < toks.size() && toks.get(k).line() <= end) {
                throw new IllegalArgumentException("linija " + end + ": tekst iza } u istoj liniji");
            }
            out.add(new Block(kind(header, braces), addresses(header, braces), join(lines, start, end), start, end,
                    headerEnd));
            nextLine = end + 1;
        }
        return out;
    }

    private static Kind kind(List<String> header, boolean braces) {
        if (header.isEmpty()) return Kind.GLOBAL;
        String first = header.get(0);
        if (!braces) return first.equals("import") ? Kind.IMPORT : Kind.OTHER;
        if (first.startsWith("(") && first.endsWith(")") || first.startsWith("&(")) return Kind.SNIPPET;
        return Kind.SITE;
    }

    private static List<String> addresses(List<String> header, boolean braces) {
        if (!braces || header.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : header) {
            for (String a : t.split(",")) {
                if (!a.isBlank()) out.add(a.strip());
            }
        }
        return List.copyOf(out);
    }

    /** Uzastopne linije samo s komentarom između {@code from} i {@code to} kao blokovi COMMENT. */
    private static void comments(List<String> lines, boolean[] comment, boolean[] covered, int from, int to,
            List<Block> out) {
        int start = -1;
        for (int l = from; l <= to + 1; l++) {
            boolean c = l <= to && comment[l] && !covered[l];
            if (c && start < 0) start = l;
            if (!c && start >= 0) {
                out.add(new Block(Kind.COMMENT, List.of(), join(lines, start, l - 1), start, l - 1, l - 1));
                start = -1;
            }
        }
    }

    /** Tekst s blokom {@code b} zamijenjenim s {@code replacement} (završetak linije dodaje se ako nedostaje). */
    public static String replace(String text, Block b, String replacement) {
        List<String> lines = splitLines(text);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.startLine() - 1; i++) sb.append(lines.get(i));
        sb.append(replacement);
        boolean more = b.endLine() < lines.size();
        if (more && !replacement.isEmpty() && !replacement.endsWith("\n")) {
            sb.append(eol(lines.get(b.endLine() - 1)));
        }
        for (int i = b.endLine(); i < lines.size(); i++) sb.append(lines.get(i));
        return sb.toString();
    }

    /**
     * Tekst bez bloka {@code b}; nestaje i jedna prazna linija uz njega (iza bloka, ili ispred njega kad je blok
     * zadnji), da ne ostanu dvije prazne linije zaredom.
     */
    public static String remove(String text, Block b) {
        List<String> lines = splitLines(text);
        int from = b.startLine() - 1;
        int to = b.endLine();
        boolean blankBefore = from == 0 || lines.get(from - 1).isBlank();
        if (blankBefore && to < lines.size() && lines.get(to).isBlank()) {
            to++;
        } else if (to == lines.size() && from > 0 && lines.get(from - 1).isBlank()) {
            from--;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from; i++) sb.append(lines.get(i));
        for (int i = to; i < lines.size(); i++) sb.append(lines.get(i));
        return sb.toString();
    }

    /**
     * Domene stranica (mala slova, redom, bez ponavljanja): bez snippeta, wildcarda, golih portova i placeholdera.
     *
     * @throws IllegalArgumentException kad se tekst ne može raščlaniti
     */
    public static List<String> domains(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (Block b : parse(text)) {
            if (b.kind() != Kind.SITE) continue;
            for (String a : b.addresses()) {
                String d = domain(a);
                if (d != null) out.add(d);
            }
        }
        return List.copyOf(out);
    }

    /** Domena iz adrese stranice: bez sheme, puta i porta; null za wildcard, goli port, IPv6 i placeholder. */
    public static String domain(String addr) {
        String a = addr.strip();
        int scheme = a.indexOf("://");
        if (scheme >= 0) a = a.substring(scheme + 3);
        int slash = a.indexOf('/');
        if (slash >= 0) a = a.substring(0, slash);
        if (a.startsWith("[")) return null;
        int colon = a.lastIndexOf(':');
        if (colon >= 0) a = a.substring(0, colon);
        if (a.isEmpty() || a.contains("*") || a.contains("{") || a.contains("\"")) return null;
        return a.toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- tokeni

    /** Tokeni cijelog teksta; {@code comment[l]}: linija l ima komentar. */
    static List<Token> tokens(String text) {
        List<Token> out = new ArrayList<>();
        lex(text, out, new boolean[splitLines(text).size() + 2]);
        return out;
    }

    private static void lex(String text, List<Token> out, boolean[] comment) {
        int line = 1;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '\n') {
                line++;
                i++;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (ch == '#') {
                comment[line] = true;
                while (i < n && text.charAt(i) != '\n') i++;
                continue;
            }
            int startLine = line;
            StringBuilder cur = new StringBuilder();
            if (text.startsWith("<<", i) && heredocMarker(text, i) != null) {
                String marker = heredocMarker(text, i);
                int nl = text.indexOf('\n', i);
                cur.append(text, i, nl);
                i = nl;
                // linije do one koja (uz uvlaku) počinje oznakom
                while (true) {
                    if (i >= n) {
                        throw new IllegalArgumentException("linija " + startLine + ": heredoc <<" + marker
                                + " nije zatvoren");
                    }
                    i++; // '\n'
                    line++;
                    int le = text.indexOf('\n', i);
                    int lineTo = le < 0 ? n : le;
                    String l = text.substring(i, lineTo);
                    String s = l.stripLeading();
                    if (s.startsWith(marker) && (s.length() == marker.length()
                            || Character.isWhitespace(s.charAt(marker.length())))) {
                        i = i + (l.length() - s.length()) + marker.length();
                        break;
                    }
                    i = lineTo;
                }
                out.add(new Token(cur.toString(), startLine, line));
                continue;
            }
            while (i < n) {
                char c = text.charAt(i);
                // kao Caddyjev lexer: navodnik otvara navodni token samo na početku tokena (6" je običan token), a
                // zatvaranje završava token, pa # iza njega ("a"#x) započinje komentar
                if ((c == '"' || c == '`') && cur.isEmpty()) {
                    int qLine = line;
                    cur.append(c);
                    i++;
                    boolean closed = false;
                    while (i < n) {
                        char q = text.charAt(i);
                        if (q == '\n') line++;
                        if (c == '"' && q == '\\' && i + 1 < n) {
                            cur.append(q).append(text.charAt(i + 1));
                            if (text.charAt(i + 1) == '\n') line++;
                            i += 2;
                            continue;
                        }
                        cur.append(q);
                        i++;
                        if (q == c) {
                            closed = true;
                            break;
                        }
                    }
                    if (!closed) {
                        throw new IllegalArgumentException("linija " + qLine + ": navodnik " + c + " nije zatvoren");
                    }
                    break;
                }
                if (Character.isWhitespace(c)) break;
                if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                    cur.append(c).append(text.charAt(i + 1));
                    i += 2;
                    continue;
                }
                cur.append(c);
                i++;
            }
            out.add(new Token(cur.toString(), startLine, line));
        }
    }

    /** Oznaka heredoca kad je {@code <<OZNAKA} zadnje na liniji ({@code [A-Za-z0-9_-]+}), inače null. */
    private static String heredocMarker(String text, int at) {
        int nl = text.indexOf('\n', at);
        if (nl < 0) return null;
        String rest = text.substring(at + 2, nl);
        if (rest.endsWith("\r")) rest = rest.substring(0, rest.length() - 1);
        return rest.matches("[A-Za-z0-9_-]+") ? rest : null;
    }

    // ---------------------------------------------------------------- linije

    /** Linije sa završecima ({@code \n} ili {@code \r\n}), da se tekst može točno ponovno složiti. */
    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int from = 0;
        while (from < text.length()) {
            int nl = text.indexOf('\n', from);
            int to = nl < 0 ? text.length() : nl + 1;
            lines.add(text.substring(from, to));
            from = to;
        }
        return lines;
    }

    private static String join(List<String> lines, int start, int end) {
        StringBuilder sb = new StringBuilder();
        for (int i = start - 1; i < end; i++) sb.append(lines.get(i));
        return sb.toString();
    }

    private static String eol(String line) {
        return line.endsWith("\r\n") ? "\r\n" : line.endsWith("\n") ? "\n" : "";
    }
}
