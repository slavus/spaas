package net.slavus.spaas.testsupport;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import net.slavus.spaas.templates.Template;

/**
 * Predložak {@code openldap} samo za testove i razvoj (proizvod ga više nema među ugrađenima: LDAP je uvijek
 * vanjski). Datoteke su u {@code src/test/resources/fixtures/openldap}.
 */
public final class DevTemplates {

    public static final String OPENLDAP = "openldap";

    private DevTemplates() {}

    public static Template openldap() {
        return Template.parse(OPENLDAP, bytes("template.yml"), bytes("compose.yml"));
    }

    /** Datoteke predloška za commit u repo ({@code templates/openldap/...}), npr. za stvaranje servisa kroz API. */
    public static Map<String, byte[]> repoFiles() {
        return Map.of("templates/openldap/template.yml", bytes("template.yml"),
                "templates/openldap/compose.yml", bytes("compose.yml"));
    }

    private static byte[] bytes(String name) {
        try (InputStream in = DevTemplates.class.getResourceAsStream("/fixtures/openldap/" + name)) {
            if (in == null) {
                throw new IllegalStateException("nema fixtures/openldap/" + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
