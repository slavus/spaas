package net.slavus.spaas.adopt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.caddy.CaddyfileRenderer;

/**
 * Ručni dio Caddyfilea (iza oznake {@link CaddyfileRenderer#MARKER}) kod usklađivanja: uklanjanje ručne stranice za
 * domenu koju preuzima generirana ruta i prepisivanje upstreamova {@code reverse_proxy} na nova imena kontejnera.
 * Blokove raščlanjuje zajednički parser {@link CaddyfileBlocks} (isti kao uređivanje ručnog dijela u GUI-ju); sve
 * ostalo ostaje bajt po bajt.
 */
final class ManualCaddyfile {

    /** Upstream {@code reverse_proxy} (ili {@code to}) u bloku {@code site}; {@code line} je indeks linije. */
    record Upstream(String site, String host, int line) {}

    private ManualCaddyfile() {}

    /** Tekst iza linije s oznakom; bez oznake cijela datoteka (kao {@link CaddyfileRenderer}). */
    static String manualPart(byte[] caddyfile) {
        return CaddyfileBlocks.manualPart(caddyfile);
    }

    /** {@code existing} za {@link CaddyfileRenderer#render} s danim ručnim dijelom. */
    static byte[] withManual(String manual) {
        return CaddyfileBlocks.withManual(manual);
    }

    /**
     * Bez stranice za {@code domain}: blok kojem je to jedina adresa nestaje (s praznom linijom iza njega), a iz bloka
     * s više adresa uklanja se samo ta adresa.
     *
     * @throws IllegalArgumentException ručni dio se ne može raščlaniti (i za {@link #upstreams} i
     *     {@link #rewriteUpstreams} s nepraznim {@code renames})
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

    /** @throws IllegalArgumentException ručni dio se ne može raščlaniti (poruka za korisnika) */
    static void requireParsable(String manual) {
        blocks(CaddyTakeover.Caddyfile.splitLines(manual));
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

    /**
     * Stranica ili snippet na vrhu ({@link CaddyfileBlocks}): linije {@code start..end} (0-based), zaglavlje do
     * linije {@code headerEnd} (s tokenom {@code {}).
     */
    private record Block(int start, int headerEnd, int end, List<String> addresses, boolean snippet) {}

    /**
     * Blokovi sa zagradama iz zajedničkog parsera.
     *
     * @throws IllegalArgumentException ručni dio se ne može raščlaniti: uklanjanje stranice i prepisivanje
     *     upstreamova se ne smiju tiho preskočiti (ručna stranica bi ostala uz generiranu, ili vodila na staro ime)
     */
    private static List<Block> blocks(List<String> lines) {
        List<CaddyfileBlocks.Block> parsed;
        try {
            parsed = CaddyfileBlocks.parse(String.join("", lines));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Ručni dio Caddyfilea (ispod oznake „" + CaddyfileRenderer.MARKER
                    + "“) se ne može raščlaniti: " + e.getMessage() + "; ispravi ga u Postavke → Caddy", e);
        }
        List<Block> out = new ArrayList<>();
        for (CaddyfileBlocks.Block b : parsed) {
            if (b.kind() == CaddyfileBlocks.Kind.SITE || b.kind() == CaddyfileBlocks.Kind.SNIPPET) {
                out.add(new Block(b.startLine() - 1, b.headerEndLine() - 1, b.endLine() - 1, b.addresses(),
                        b.kind() == CaddyfileBlocks.Kind.SNIPPET));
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
}
