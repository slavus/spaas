package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.slavus.spaas.caddy.CaddyfileBlocks.Block;
import net.slavus.spaas.caddy.CaddyfileBlocks.Kind;
import org.junit.jupiter.api.Test;

class CaddyfileBlocksTest {

    /** Ručni dio sa svim oblicima koje parser mora prepoznati. */
    static final String MANUAL = """
            # stari proxy
            # drugi red komentara

            (common) {
            	encode gzip
            	header X-Brace "}"
            }

            import sites/*.caddy

            a.example.com, www.example.com,
            b.example.com {
            	import common
            	@api path /api/*
            	handle @api {
            		reverse_proxy api:8080 {
            			header_up X-Real-IP {remote_host}
            		}
            	}
            	respond `tekst s } i {` 200 # komentar iza
            }

            {$SITE_ADDRESS} {
            	respond <<HTML
            		<p>{ nije blok }</p>
            		}
            		HTML 200
            }

            &(app-proxy) {
            	reverse_proxy app:80
            }
            """;

    /** Caddyfile iz AdoptE2EIT (korisnikov stari proxy), bez globalnog bloka kakav ostaje u ručnom dijelu. */
    static final String ADOPT_E2E = """
            old.test.local {
            \ttls internal
            \treverse_proxy demo-web-1:80
            }

            demo.test.local {
            \ttls internal
            \trespond "staro"
            }

            shop.test.local {
            \ttls internal
            \treverse_proxy shop-web-1:80
            }
            """;

    /** Stari Caddyfile iz CaddyTakeoverTest (plan 2). */
    static final String TAKEOVER = """
            # stari proxy
            {
            	email old@example.com
            	admin localhost:2019
            	servers {
            		protocols h1 h2
            	}
            }

            (common) {
            	encode gzip
            	header X-Brace "}"
            }

            a.example.com, www.example.com {
            	import common
            	import extra.caddy
            	import /opt/old/conf/abs.caddy
            	reverse_proxy app:80
            }

            http://plain.example.com {
            	respond "plain"
            }

            https://b.example.com:8443 {
            	reverse_proxy b:80
            }

            *.wild.example.com {
            	respond "wild"
            }

            :8080 {
            	respond "ok"
            }
            """;

    @Test
    void blocksParsedAndUneditedTextByteIdentical() {
        List<Block> blocks = CaddyfileBlocks.parse(MANUAL);

        assertEquals(List.of(Kind.COMMENT, Kind.SNIPPET, Kind.IMPORT, Kind.SITE, Kind.SITE, Kind.SNIPPET),
                blocks.stream().map(Block::kind).toList());
        Block comment = blocks.get(0);
        assertEquals(1, comment.startLine());
        assertEquals(2, comment.endLine());
        assertEquals("# stari proxy\n# drugi red komentara\n", comment.text());
        assertEquals(List.of("(common)"), blocks.get(1).addresses());
        assertEquals(4, blocks.get(1).startLine());
        assertEquals(7, blocks.get(1).endLine());
        assertEquals("import sites/*.caddy\n", blocks.get(2).text());
        Block site = blocks.get(3);
        assertEquals(List.of("a.example.com", "www.example.com", "b.example.com"), site.addresses());
        assertEquals(11, site.startLine());
        assertEquals(12, site.headerEndLine());
        assertEquals(21, site.endLine());
        Block placeholder = blocks.get(4);
        assertEquals(List.of("{$SITE_ADDRESS}"), placeholder.addresses());
        assertEquals(23, placeholder.startLine());
        assertEquals(28, placeholder.endLine());
        assertEquals(30, blocks.get(5).startLine());

        // uređivanje jednog bloka: sve ostalo ostaje bajt po bajt
        String edited = CaddyfileBlocks.replace(MANUAL, site, "c.example.com {\n\trespond \"novo\"\n}\n");
        int before = MANUAL.indexOf("a.example.com");
        int after = MANUAL.indexOf("\n\n{$SITE_ADDRESS}");
        assertEquals(MANUAL.substring(0, before) + "c.example.com {\n\trespond \"novo\"\n}"
                + MANUAL.substring(after), edited);
        assertEquals(MANUAL, CaddyfileBlocks.replace(MANUAL, site, site.text()));
    }

    @Test
    void realWorldFixturesRoundTripPerBlock() {
        for (String text : List.of(MANUAL, ADOPT_E2E, TAKEOVER, ADOPT_E2E.replace("\n", "\r\n"))) {
            List<Block> blocks = CaddyfileBlocks.parse(text);
            StringBuilder joined = new StringBuilder();
            for (Block b : blocks) joined.append(b.text());
            // izvan blokova su samo prazne linije
            assertEquals(text.replaceAll("(?m)^[ \\t]*\\r?\\n", ""), joined.toString().replaceAll("(?m)^[ \\t]*\\r?\\n",
                    ""));
            for (Block b : blocks) {
                assertEquals(text, CaddyfileBlocks.replace(text, b, b.text()));
            }
        }
        List<Block> adopt = CaddyfileBlocks.parse(ADOPT_E2E);
        assertEquals(3, adopt.size());
        assertEquals(List.of("demo.test.local"), adopt.get(1).addresses());
        String crlf = ADOPT_E2E.replace("\n", "\r\n");
        Block demo = CaddyfileBlocks.parse(crlf).get(1);
        assertTrue(demo.text().endsWith("}\r\n"));
        assertEquals(crlf.replace("demo.test.local {\r\n\ttls internal\r\n\trespond \"staro\"\r\n}\r\n\r\n", ""),
                CaddyfileBlocks.remove(crlf, demo));

        List<Block> takeover = CaddyfileBlocks.parse(TAKEOVER);
        assertEquals(List.of(Kind.COMMENT, Kind.GLOBAL, Kind.SNIPPET, Kind.SITE, Kind.SITE, Kind.SITE, Kind.SITE,
                Kind.SITE), takeover.stream().map(Block::kind).toList());
        assertEquals(List.of("a.example.com", "www.example.com", "plain.example.com", "b.example.com"),
                CaddyfileBlocks.domains(TAKEOVER));
    }

    @Test
    void removeDropsBlockAndOneBlankLine() {
        List<Block> blocks = CaddyfileBlocks.parse(ADOPT_E2E);
        assertEquals("""
                old.test.local {
                \ttls internal
                \treverse_proxy demo-web-1:80
                }

                shop.test.local {
                \ttls internal
                \treverse_proxy shop-web-1:80
                }
                """, CaddyfileBlocks.remove(ADOPT_E2E, blocks.get(1)));
        assertEquals("""
                old.test.local {
                \ttls internal
                \treverse_proxy demo-web-1:80
                }

                demo.test.local {
                \ttls internal
                \trespond "staro"
                }
                """, CaddyfileBlocks.remove(ADOPT_E2E, blocks.get(2)));
    }

    @Test
    void unbalancedOrUnterminatedIsRejectedWithLine() {
        IllegalArgumentException open = assertThrows(IllegalArgumentException.class,
                () -> CaddyfileBlocks.parse("a.hr {\n\trespond ok\n\nb.hr {\n}\n"));
        assertTrue(open.getMessage().contains("linija 1"), open.getMessage());
        IllegalArgumentException close = assertThrows(IllegalArgumentException.class,
                () -> CaddyfileBlocks.parse("a.hr {\n}\n}\n"));
        assertTrue(close.getMessage().contains("linija 3"), close.getMessage());
        IllegalArgumentException quote = assertThrows(IllegalArgumentException.class,
                () -> CaddyfileBlocks.parse("a.hr {\n\trespond \"bez kraja\n}\n"));
        assertTrue(quote.getMessage().contains("linija 2"), quote.getMessage());
        IllegalArgumentException heredoc = assertThrows(IllegalArgumentException.class,
                () -> CaddyfileBlocks.parse("a.hr {\n\trespond <<EOF\n\ttekst\n}\n"));
        assertTrue(heredoc.getMessage().contains("linija 2"), heredoc.getMessage());
    }

    @Test
    void quoteOnlyStartsTokenAtTokenStartLikeCaddy() {
        // Caddyjev lexer: navodnik usred tokena je običan znak
        String inches = "a.hr {\n\trespond 6\" tall\n}\n";
        List<CaddyfileBlocks.Block> b = CaddyfileBlocks.parse(inches);
        assertEquals(1, b.size());
        assertEquals(inches, b.get(0).text());
        assertEquals(List.of("a.hr", "{", "respond", "6\"", "tall", "}"),
                CaddyfileBlocks.tokens(inches).stream().map(CaddyfileBlocks.Token::text).toList());
        assertEquals(List.of("foo\"bar", "x"),
                CaddyfileBlocks.tokens("foo\"bar x\n").stream().map(CaddyfileBlocks.Token::text).toList());
        // zatvoreni navodnik završava token, pa je # iza njega komentar (i } u njemu ne zatvara blok)
        assertEquals(List.of("a.hr", "{", "respond", "\"a\"", "}"),
                CaddyfileBlocks.tokens("a.hr {\n\trespond \"a\"#x }\n}\n").stream()
                        .map(CaddyfileBlocks.Token::text).toList());
        assertEquals(List.of("\"a\"", "b"),
                CaddyfileBlocks.tokens("\"a\"b\n").stream().map(CaddyfileBlocks.Token::text).toList());
        // # usred tokena nije komentar
        assertEquals(List.of("foo#bar"),
                CaddyfileBlocks.tokens("foo#bar\n").stream().map(CaddyfileBlocks.Token::text).toList());
    }

    @Test
    void domainsSkipSnippetsPlaceholdersWildcardsAndPorts() {
        assertEquals(List.of("a.example.com", "www.example.com", "b.example.com"), CaddyfileBlocks.domains(MANUAL));
        assertEquals(List.of(), CaddyfileBlocks.domains(""));
        assertEquals("x.hr", CaddyfileBlocks.domain("https://X.hr:443/put"));
    }

    @Test
    void manualPartAfterMarkerAndWithManual() {
        byte[] full = ("# gen\n" + CaddyfileRenderer.MARKER + "\r\n" + ADOPT_E2E)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(ADOPT_E2E, CaddyfileBlocks.manualPart(full));
        assertEquals(ADOPT_E2E, CaddyfileBlocks.manualPart(ADOPT_E2E.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("", CaddyfileBlocks.manualPart(null));
        assertEquals("# gen\n", CaddyfileBlocks.generatedPart(full));
        assertEquals(ADOPT_E2E, CaddyfileBlocks.manualPart(CaddyfileBlocks.withManual(ADOPT_E2E)));
    }
}
