package net.slavus.spaas.adopt;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.caddy.CaddyfileRenderer;

/**
 * Ručni dio Caddyfilea (iza oznake {@link CaddyfileRenderer#MARKER}) kod usklađivanja: uklanjanje ručne stranice za
 * domenu koju preuzima generirana ruta i prepisivanje upstreamova {@code reverse_proxy} na nova imena kontejnera.
 * Raščlanjuje se istim tokenima kao kod preuzimanja Caddyja ({@link CaddyTakeover.Caddyfile}); sve ostalo ostaje
 * bajt po bajt.
 */
final class ManualCaddyfile {

    /** Upstream {@code reverse_proxy} (ili {@code to}) u bloku {@code site}; {@code line} je indeks linije. */
    record Upstream(String site, String host, int line) {}

    private ManualCaddyfile() {}

    /** Tekst iza linije s oznakom; bez oznake cijela datoteka (kao {@link CaddyfileRenderer}). */
    static String manualPart(byte[] caddyfile) {
        if (caddyfile == null) {
            return "";
        }
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        StringBuilder manual = new StringBuilder();
        boolean afterMarker = false;
        for (String line : CaddyTakeover.Caddyfile.splitLines(text)) {
            if (afterMarker) {
                manual.append(line);
            } else if (stripEol(line).equals(CaddyfileRenderer.MARKER)) {
                afterMarker = true;
            }
        }
        return afterMarker ? manual.toString() : text;
    }

    /** {@code existing} za {@link CaddyfileRenderer#render} s danim ručnim dijelom. */
    static byte[] withManual(String manual) {
        return (CaddyfileRenderer.MARKER + "\n" + manual).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Bez stranice za {@code domain}: blok kojem je to jedina adresa nestaje (s praznom linijom iza njega), a iz bloka
     * s više adresa uklanja se samo ta adresa.
     */
    static String removeSite(String manual, String domain) {
        List<String> lines = CaddyTakeover.Caddyfile.splitLines(manual);
        List<String> out = new ArrayList<>();
        int pos = 0;
        for (Block b : blocks(lines)) {
            for (int i = pos; i < b.start; i++) out.add(lines.get(i));
            pos = b.end + 1;
            List<String> addrs = b.addresses();
            List<String> keep = addrs.stream().filter(a -> !domain.equalsIgnoreCase(
                    String.valueOf(CaddyTakeover.Caddyfile.domain(a)))).toList();
            if (keep.size() == addrs.size() || b.snippet()) {
                for (int i = b.start; i <= b.end; i++) out.add(lines.get(i));
            } else if (keep.isEmpty()) {
                boolean blankBefore = out.isEmpty() || out.get(out.size() - 1).isBlank();
                if (blankBefore && pos < lines.size() && lines.get(pos).isBlank()) pos++;
            } else {
                String open = lines.get(b.headerEnd);
                String indent = open.substring(0, open.length() - open.stripLeading().length());
                out.add(indent + String.join(", ", keep) + " {" + eol(open));
                for (int i = b.headerEnd + 1; i <= b.end; i++) out.add(lines.get(i));
            }
        }
        for (int i = pos; i < lines.size(); i++) out.add(lines.get(i));
        return String.join("", out);
    }

    /** Upstreamovi {@code reverse_proxy} i {@code to} redom pojavljivanja (bez placeholdera). */
    static List<Upstream> upstreams(String manual) {
        List<Upstream> out = new ArrayList<>();
        List<String> lines = CaddyTakeover.Caddyfile.splitLines(manual);
        for (Block b : blocks(lines)) {
            String site = String.join(", ", b.addresses());
            forEachUpstreamToken(lines, b, (lineNo, token) -> {
                String host = host(token);
                if (host != null) out.add(new Upstream(site, host, lineNo));
            });
        }
        return out;
    }

    /** Upstreamovi čiji je host u {@code renames} dobivaju novi host; shema, port i ostatak linije ostaju. */
    static String rewriteUpstreams(String manual, Map<String, String> renames) {
        if (renames.isEmpty()) {
            return manual;
        }
        List<String> lines = new ArrayList<>(CaddyTakeover.Caddyfile.splitLines(manual));
        for (Block b : blocks(lines)) {
            forEachUpstreamToken(lines, b, (lineNo, token) -> {
                String host = host(token);
                String to = host == null ? null : renames.get(host);
                if (to == null) return;
                String line = lines.get(lineNo);
                int at = indexOfToken(line, token);
                if (at < 0) return;
                int h = token.indexOf(host);
                String replaced = token.substring(0, h) + to + token.substring(h + host.length());
                lines.set(lineNo, line.substring(0, at) + replaced + line.substring(at + token.length()));
            });
        }
        return String.join("", lines);
    }

    // ---- raščlanjivanje ----

    /** Blok na vrhu: linije {@code start..end}, zaglavlje do linije {@code headerEnd} (s tokenom {@code {}). */
    private record Block(int start, int headerEnd, int end, List<String> header) {
        List<String> addresses() {
            List<String> out = new ArrayList<>();
            for (String t : header) {
                for (String a : t.split(",")) {
                    if (!a.isBlank()) out.add(a.strip());
                }
            }
            return out;
        }

        boolean snippet() {
            return !header.isEmpty() && header.get(0).startsWith("(");
        }
    }

    private static List<Block> blocks(List<String> lines) {
        List<Block> out = new ArrayList<>();
        int depth = 0;
        int start = -1;
        List<String> pending = new ArrayList<>();
        int headerEnd = -1;
        List<String> header = null;
        for (int i = 0; i < lines.size(); i++) {
            List<String> t = CaddyTakeover.Caddyfile.tokens(lines.get(i));
            if (depth == 0 && !t.isEmpty()) {
                if (start < 0) start = i;
                int open = t.indexOf("{");
                if (open >= 0) {
                    pending.addAll(t.subList(0, open));
                    header = List.copyOf(pending);
                    headerEnd = i;
                    pending.clear();
                } else if (t.get(t.size() - 1).endsWith(",")) {
                    pending.addAll(t);
                } else {
                    pending.clear();
                    start = -1;
                }
            }
            for (String tok : t) {
                if (tok.equals("{")) depth++;
                else if (tok.equals("}")) depth = Math.max(0, depth - 1);
            }
            if (depth == 0 && header != null) {
                out.add(new Block(start, headerEnd, i, header));
                header = null;
                start = -1;
            }
        }
        return out;
    }

    @FunctionalInterface
    private interface TokenAction {
        void accept(int line, String token);
    }

    /** Argumenti {@code reverse_proxy [matcher] <upstream...>} i {@code to <upstream...>} unutar njegova bloka. */
    private static void forEachUpstreamToken(List<String> lines, Block b, TokenAction action) {
        int depth = 0;
        int proxyDepth = -1;
        for (int i = b.headerEnd; i <= b.end; i++) {
            List<String> t = CaddyTakeover.Caddyfile.tokens(lines.get(i));
            int lineDepth = depth;
            if (i > b.headerEnd && !t.isEmpty()) {
                if (t.get(0).equals("reverse_proxy")) {
                    int from = 1;
                    if (t.size() > 1 && isMatcher(t.get(1))) from = 2;
                    for (int j = from; j < t.size() && !t.get(j).equals("{"); j++) action.accept(i, t.get(j));
                    if (t.get(t.size() - 1).equals("{")) proxyDepth = lineDepth + 1;
                } else if (t.get(0).equals("to") && proxyDepth >= 0 && lineDepth == proxyDepth) {
                    for (int j = 1; j < t.size() && !t.get(j).equals("{"); j++) action.accept(i, t.get(j));
                }
            }
            for (String tok : t) {
                if (tok.equals("{")) depth++;
                else if (tok.equals("}")) depth--;
            }
            if (proxyDepth >= 0 && depth < proxyDepth) proxyDepth = -1;
        }
    }

    private static boolean isMatcher(String token) {
        return token.startsWith("@") || token.startsWith("/") || token.equals("*");
    }

    /** Host upstreama {@code [shema://]host[:port]}; null za placeholder, IPv6 i prazno. */
    static String host(String token) {
        String s = CaddyTakeover.Caddyfile.unquote(token);
        if (s.contains("{") || s.startsWith("[")) return null;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.isEmpty() ? null : s;
    }

    /** Početak tokena kao cijele riječi u liniji (iza razmaka ili na početku). */
    private static int indexOfToken(String line, String token) {
        int from = 0;
        while (true) {
            int at = line.indexOf(token, from);
            if (at < 0) return -1;
            boolean startOk = at == 0 || Character.isWhitespace(line.charAt(at - 1));
            int end = at + token.length();
            boolean endOk = end >= line.length() || Character.isWhitespace(line.charAt(end));
            if (startOk && endOk) return at;
            from = at + 1;
        }
    }

    private static String eol(String line) {
        return line.endsWith("\r\n") ? "\r\n" : line.endsWith("\n") ? "\n" : "";
    }

    private static String stripEol(String line) {
        String l = line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
        return l.endsWith("\r") ? l.substring(0, l.length() - 1) : l;
    }
}
