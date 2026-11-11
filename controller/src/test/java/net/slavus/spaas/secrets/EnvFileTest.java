package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EnvFileTest {

    @Test
    void roundTripsTrickyValues() {
        for (String v : List.of("a=b", "x # y", "  razmak ", "", "\"dvostruki\"")) {
            EnvFile f = new EnvFile(List.of()).with("K", v);
            EnvFile back = EnvFile.parse(f.serialize());
            assertEquals(v, back.entries().get(0).value(), "vrijednost: [" + v + "]");
        }
    }

    @Test
    void serializesRawAndQuoted() {
        EnvFile f = new EnvFile(List.of()).with("A", "http://x.y/z:1").with("B", "a b").with("C", "");
        assertEquals("A=http://x.y/z:1\nB='a b'\nC=\n", new String(f.serialize(), StandardCharsets.UTF_8));
    }

    @Test
    void parsesSkippingCommentsAndBlanks() {
        EnvFile f = EnvFile.parse("# komentar\n\nA=1\nB='x # y'\nC=a=b\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(3, f.entries().size());
        assertEquals("1", f.entries().get(0).value());
        assertEquals("x # y", f.entries().get(1).value());
        assertEquals("a=b", f.entries().get(2).value());
    }

    @Test
    void rejectsSingleQuote() {
        EnvFile.InvalidEntryException e = assertThrows(EnvFile.InvalidEntryException.class,
                () -> new EnvFile(List.of()).with("K", "it's"));
        assertEquals("Vrijednost varijable K ne smije sadržavati jednostruki navodnik", e.getMessage());
        assertEquals("K", e.key());
    }

    @Test
    void rejectsNewlinesInValues() {
        for (String v : List.of("a\nB=injekcija", "a\rb", "\n")) {
            EnvFile.InvalidEntryException e = assertThrows(EnvFile.InvalidEntryException.class,
                    () -> new EnvFile(List.of(new EnvEntry("K", v, false))), v);
            assertTrue(e.getMessage().contains("K") && e.getMessage().contains("novi red"), e.getMessage());
        }
    }

    @Test
    void rejectsInvalidKeys() {
        for (String k : List.of("", "1A", "A B", "A=B", "A\nB", "A-B", " A", "Č")) {
            EnvFile.InvalidEntryException e = assertThrows(EnvFile.InvalidEntryException.class,
                    () -> new EnvFile(List.of()).with(k, "v"), "[" + k + "]");
            assertTrue(e.getMessage().startsWith("Neispravan ključ varijable"), e.getMessage());
        }
        assertEquals("_a1", new EnvFile(List.of()).with("_a1", "v").entries().get(0).key());
    }

    @Test
    void parseRejectsInvalidKeyInsteadOfSilentlyKeepingIt() {
        assertThrows(EnvFile.InvalidEntryException.class,
                () -> EnvFile.parse("export A=1\n".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void secretDetection() {
        assertTrue(EnvFile.isSecretKey("DB_PASSWORD"));
        assertTrue(EnvFile.isSecretKey("api_token"));
        assertTrue(EnvFile.isSecretKey("N8N_ENCRYPTION_KEY"));
        assertTrue(EnvFile.isSecretKey("SECRET"));
        assertTrue(EnvFile.isSecretKey("KEYCLOAK_HOSTNAME"));
        assertFalse(EnvFile.isSecretKey("TZ"));
        assertFalse(EnvFile.isSecretKey("WEBHOOK_URL"));
        // kratica PW (npr. LDAP_INIT_ROOT_USER_PW u predlošku openldap) je također tajna
        assertTrue(EnvFile.isSecretKey("LDAP_INIT_ROOT_USER_PW"));
        assertTrue(EnvFile.isSecretKey("MYSQL_PWD"));
        assertFalse(EnvFile.isSecretKey("PWD"));
        assertFalse(EnvFile.isSecretKey("PW_POLICY_URL"));
    }

    @Test
    void withReplacesInPlaceAndWithoutRemoves() {
        EnvFile f = new EnvFile(List.of()).with("A", "1").with("B", "2").with("A", "3");
        assertEquals(List.of("A", "B"), f.entries().stream().map(EnvEntry::key).toList());
        assertEquals("3", f.entries().get(0).value());
        assertTrue(f.entries().get(0).secret() == EnvFile.isSecretKey("A"));
        assertEquals(List.of("B"), f.without("A").entries().stream().map(EnvEntry::key).toList());
        assertEquals(2, f.entries().size());
    }

    @Test
    void changedKeysListsOnlyKeys() {
        EnvFile a = new EnvFile(List.of()).with("A", "1").with("B", "2").with("C", "3");
        EnvFile b = new EnvFile(List.of()).with("A", "1").with("B", "x").with("D", "4");
        assertEquals(Set.of("B", "C", "D"), a.changedKeys(b));
    }

    @Test
    void commentsAndSecretOverridesSurviveRoundTrip() {
        String src = """
                # baza
                DB_HOST=db

                # spaas:plain KEYCLOAK_HOSTNAME
                KEYCLOAK_HOSTNAME=auth.example.org
                # spaas:secret SMTP_LOGIN
                SMTP_LOGIN=ana
                DB_PASSWORD=x
                # kraj
                """;
        EnvFile f = EnvFile.parse(src.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("DB_HOST", "KEYCLOAK_HOSTNAME", "SMTP_LOGIN", "DB_PASSWORD"),
                f.entries().stream().map(EnvEntry::key).toList());
        assertEquals("# baza", f.entries().get(0).comment());
        assertEquals("", f.entries().get(1).comment(), "prazan red prije ključa ostaje, direktiva nije komentar");
        assertFalse(f.entries().get(1).secret(), "ručno: nije tajna iako ime sadrži KEY");
        assertTrue(f.entries().get(2).secret(), "ručno: tajna iako ime to ne kaže");
        assertTrue(f.entries().get(3).secret());
        assertEquals("# kraj", f.footer());
        assertEquals(src, new String(f.serialize(), StandardCharsets.UTF_8));
    }

    @Test
    void secretFlagEqualToNameDefaultWritesNoDirective() {
        EnvFile f = new EnvFile(List.of(new EnvEntry("DB_PASSWORD", "x", true), new EnvEntry("TZ", "UTC", false)));
        assertEquals("DB_PASSWORD=x\nTZ=UTC\n", new String(f.serialize(), StandardCharsets.UTF_8));
    }

    @Test
    void staleDirectiveForMissingKeyIsDropped() {
        EnvFile f = EnvFile.parse("# spaas:secret NEMA\nA=1\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("A=1\n", new String(f.serialize(), StandardCharsets.UTF_8));
    }

    @Test
    void commentMustNotSmuggleAssignments() {
        assertThrows(EnvFile.InvalidEntryException.class,
                () -> new EnvFile(List.of(new EnvEntry("A", "1", false, "# ok\nB=injekcija"))));
        assertThrows(EnvFile.InvalidEntryException.class,
                () -> new EnvFile(List.of(new EnvEntry("A", "1", false)), "# ok\rB=x"));
        assertThrows(EnvFile.InvalidEntryException.class,
                () -> new EnvFile(List.of(new EnvEntry("A", "1", false, "# spaas:plain A"))),
                "direktiva se ne može podmetnuti kroz komentar");
    }

    @Test
    void withKeepsCommentAndManualFlag() {
        EnvFile f = new EnvFile(List.of(new EnvEntry("SMTP_LOGIN", "a", true, "# prijava")));
        EnvEntry e = f.with("SMTP_LOGIN", "b").entries().get(0);
        assertEquals(new EnvEntry("SMTP_LOGIN", "b", true, "# prijava"), e);
    }

    @Test
    void commentedOutSecretAssignmentsAreMaskedAndRestored() {
        EnvFile old = EnvFile.parse("""
                # stara: DB_PASSWORD=tajna1
                #DB_PASSWORD=tajna1
                # export API_TOKEN = tok
                #TZ=Europe/Zagreb
                DB_PASSWORD=tajna2
                """.getBytes(StandardCharsets.UTF_8));
        String masked = EnvFile.maskComment(old.entries().get(0).comment(), old);

        assertEquals("""
                # stara: DB_PASSWORD=••••
                #DB_PASSWORD=••••
                # export API_TOKEN = ••••
                #TZ=Europe/Zagreb""", masked);
        assertFalse(masked.contains("tajna1") || masked.contains("tok"), masked);
        assertEquals(old.entries().get(0).comment(), EnvFile.unmaskComment(masked, old));
        assertEquals("#DB_PASSWORD=nova", EnvFile.unmaskComment("#DB_PASSWORD=nova", old));
    }

    /**
     * Obrisana tajna s ručnom oznakom (ime nije tajno): maskirani red komentara se ne vraća u izvorni oblik, jer novi
     * .env ključ više ne bi skrivao. I doslovna vrijednost tajne ostaje maskirana kad tajne više nema.
     */
    @Test
    void unmaskOnlyWhileStillSecretInResult() {
        EnvFile old = EnvFile.parse("""
                # spaas:secret API_URL
                API_URL=https://tajni.example.hr/kljuc-77
                #API_URL=Stara-Tajna-99
                # kopija: https://tajni.example.hr/kljuc-77
                TZ=UTC
                """.getBytes(StandardCharsets.UTF_8));
        String comment = old.entries().get(1).comment();
        String masked = EnvFile.maskComment(comment, old, true);
        assertEquals("#API_URL=••••\n# kopija: ••••", masked);
        // bez maskiranja vrijednosti (vlasnik) doslovna kopija ostaje vidljiva
        assertEquals("#API_URL=••••\n# kopija: https://tajni.example.hr/kljuc-77", EnvFile.maskComment(comment, old));

        // API_URL i dalje tajna s istom vrijednošću: izvorni redovi se vraćaju
        assertEquals(comment, EnvFile.unmaskComment(masked, old, old));
        // API_URL obrisan: ništa se ne vraća
        EnvFile without = new EnvFile(List.of(new EnvEntry("TZ", "UTC", false, masked)), null);
        assertEquals(masked, EnvFile.unmaskComment(masked, old, without));
        // API_URL bez oznake tajne (nova vrijednost): ni tada
        EnvFile plain = new EnvFile(List.of(new EnvEntry("API_URL", "x", false), new EnvEntry("TZ", "UTC", false,
                masked)), null);
        assertEquals(masked, EnvFile.unmaskComment(masked, old, plain));
        // tajna s novom vrijednošću: zakomentirana dodjela se vraća (i dalje tajna), doslovna kopija stare ne
        EnvFile changed = new EnvFile(List.of(new EnvEntry("API_URL", "nova-vrijednost", true),
                new EnvEntry("TZ", "UTC", false, masked)), null);
        assertEquals("#API_URL=Stara-Tajna-99\n# kopija: ••••", EnvFile.unmaskComment(masked, old, changed));
    }

    /** Nezatvoren navodnik u zakomentiranoj tajni ne smije progutati sljedeće retke komentara. */
    @Test
    void unclosedQuoteInCommentedSecretStaysOnItsLine() {
        EnvFile old = EnvFile.parse("""
                #DB_PASSWORD='tajna1
                #TZ=Europe/Zagreb
                #API_TOKEN="tok
                # obična bilješka
                DB_PASSWORD=tajna2
                """.getBytes(StandardCharsets.UTF_8));
        String masked = EnvFile.maskComment(old.entries().get(0).comment(), old);

        assertEquals("""
                #DB_PASSWORD=••••
                #TZ=Europe/Zagreb
                #API_TOKEN=••••
                # obična bilješka""", masked);
        assertEquals(old.entries().get(0).comment(), EnvFile.unmaskComment(masked, old));
    }

    @Test
    void lenientAcceptsExportAndDoubleQuotes() {
        String src = "export A=1\nB=\"dvostruki # x\"\nexport C='jednostruki'\n";
        EnvFile.LenientResult r = EnvFile.parseLenient(src.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of(), r.skipped());
        assertEquals(List.of("A", "B", "C"), r.env().entries().stream().map(EnvEntry::key).toList());
        assertEquals("dvostruki # x", r.env().entries().get(1).value());
        assertEquals("jednostruki", r.env().entries().get(2).value());
    }

    @Test
    void lenientReportsQuotingAndKeepsCommentsAndDirectivesOnRequest() {
        String src = "# o A\nA=\"${X}\"\n# spaas:secret B\nB='b'\nC=c\n# kraj\n";
        EnvFile.LenientResult r = EnvFile.parseLenient(src.getBytes(StandardCharsets.UTF_8), true);

        assertEquals(Map.of("A", EnvFile.DOUBLE_QUOTING, "B", EnvFile.SINGLE_QUOTING, "C", EnvFile.RAW_QUOTING),
                r.quoting());
        assertEquals("# o A", r.env().entries().get(0).comment());
        assertTrue(r.env().isSecret("B"));
        assertEquals("# kraj", r.env().footer());
        // bez komentara (zadano): kao dosad
        EnvFile plain = EnvFile.parseLenient(src.getBytes(StandardCharsets.UTF_8)).env();
        assertNull(plain.entries().get(0).comment());
        assertFalse(plain.isSecret("B"));

        assertTrue(EnvFile.sameMeaning("obicno", EnvFile.DOUBLE_QUOTING, EnvFile.SINGLE_QUOTING));
        assertFalse(EnvFile.sameMeaning("${X}", EnvFile.DOUBLE_QUOTING, EnvFile.SINGLE_QUOTING));
        assertTrue(EnvFile.sameMeaning("${X}", EnvFile.DOUBLE_QUOTING, EnvFile.RAW_QUOTING));
        assertFalse(EnvFile.sameMeaning("a\\n", EnvFile.DOUBLE_QUOTING, EnvFile.RAW_QUOTING));
        assertEquals(EnvFile.SINGLE_QUOTING, EnvFile.storedQuoting("${X}"));
    }

    @Test
    void lenientSkipsApostropheInDoubleQuotesNamingKeyOnly() {
        String src = "A=1\nSECRET_B=\"it's\"\nsmece bez jednako\n1BAD=x\nD=4\n";
        EnvFile.LenientResult r = EnvFile.parseLenient(src.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("A", "D"), r.env().entries().stream().map(EnvEntry::key).toList());
        assertEquals(3, r.skipped().size(), r.skipped().toString());
        assertTrue(r.skipped().stream().anyMatch(m -> m.contains("SECRET_B")), r.skipped().toString());
        assertTrue(r.skipped().stream().noneMatch(m -> m.contains("it's")), r.skipped().toString());
        assertThrows(EnvFile.InvalidEntryException.class,
                () -> EnvFile.parse("SECRET_B=\"it's\"\n".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void lenientInlineCommentLikeCompose() {
        String src = "A=foo #komentar\nB=foo#bez\nC=\"x #y\" # kom\nD='z' #k\nE=\"q #r\"\nF=v\t# tab\n";

        EnvFile env = EnvFile.parseLenient(src.getBytes(StandardCharsets.UTF_8)).env();

        Map<String, String> v = new java.util.LinkedHashMap<>();
        env.entries().forEach(e -> v.put(e.key(), e.value()));
        assertEquals(Map.of("A", "foo", "B", "foo#bez", "C", "x #y", "D", "z", "E", "q #r", "F", "v"), v);
    }
}
