package net.slavus.spaas.templates;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;

/**
 * Iscrtava predložak za novi servis: generira tajne na kontroleru, zamjenjuje {@code ${secret:KEY}}, {@code ${domain}}
 * i {@code ${name}} u {@code env} i {@code compose.yml}. Sve ostale {@code ${X}} i {@code $${X}} ostaju docker
 * composeu. Tajne završavaju samo u {@link Rendered#env()} (u gitu kao {@code .env.age}), nikad u composeu.
 */
public final class TemplateRenderer {

    /** {@code compose} je tekst za {@code compose.yml}; {@code appSpec} nema node (bira ga čarobnjak). */
    public record Rendered(byte[] compose, EnvFile env, ServiceSpec appSpec) {}

    static final int SECRET_LENGTH = 32;
    static final int HEX_SECRET_LENGTH = 64;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final String HEX = "0123456789abcdef";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(secret:[A-Za-z0-9_]*|domain|name)}");

    private TemplateRenderer() {}

    public static Rendered render(Template t, String name, String domain) {
        // SecureRandom po pozivu, ne u polju: native image ne dopušta statičku instancu (vidi SessionStore)
        return render(t, name, domain, new SecureRandom());
    }

    static Rendered render(Template t, String name, String domain, SecureRandom random) {
        ServiceName.validate(name);
        if (domain != null && !ComposeValidator.isValidDomain(domain)) {
            throw new IllegalArgumentException("Neispravna domena: " + domain);
        }
        if (t.expose() != null && domain == null) {
            throw new IllegalArgumentException("Predložak " + t.id() + " ima izloženi kontejner, pa treba domenu");
        }

        Map<String, String> values = new HashMap<>();
        values.put("name", name);
        if (domain != null) {
            values.put("domain", domain);
        }
        for (String key : t.secretKeys()) {
            values.put("secret:" + key,
                    t.isHex(key) ? random(random, HEX, HEX_SECRET_LENGTH) : random(random, ALPHABET, SECRET_LENGTH));
        }

        List<EnvEntry> entries = new ArrayList<>();
        t.env().forEach((k, v) -> entries.add(new EnvEntry(k, substitute(v, values, t.id()), EnvFile.isSecretKey(k))));
        String compose = substitute(t.compose(), values, t.id());

        ServiceSpec.Backup backup = t.backup() == null ? null
                : new ServiceSpec.Backup(t.backup().mode(), null, null, null, t.backup().pre(), t.backup().post());
        ServiceSpec.Expose expose =
                t.expose() == null ? null : new ServiceSpec.Expose(t.expose().container(), t.expose().port());
        ServiceSpec spec = new ServiceSpec(name, null, null, expose == null ? null : domain, expose, null, backup,
                null);
        return new Rendered(compose.getBytes(StandardCharsets.UTF_8), new EnvFile(entries), spec);
    }

    private static String substitute(String text, Map<String, String> values, String templateId) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String v = values.get(m.group(1));
            if (v == null) {
                throw new IllegalArgumentException(
                        "Predložak " + templateId + " koristi ${" + m.group(1) + "}, a vrijednost nije dostupna");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(v));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String random(SecureRandom random, String alphabet, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return sb.toString();
    }
}
