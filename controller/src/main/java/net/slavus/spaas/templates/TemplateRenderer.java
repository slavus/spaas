package net.slavus.spaas.templates;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.ServiceDeployer;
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

    /** {@code compose} je tekst za {@code compose.yml}; {@code appSpec} nema node (bira ga čarobnjak);
     * {@code postInstall} ima iscrtane argv liste (mogu sadržavati tajne: samo za izvođenje, ne za git ni log). */
    public record Rendered(byte[] compose, EnvFile env, ServiceSpec appSpec, List<Template.PostInstall> postInstall) {}

    static final int SECRET_LENGTH = 32;
    static final int HEX_SECRET_LENGTH = 64;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final String HEX = "0123456789abcdef";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(secret:[A-Za-z0-9_]*|domain|name|baseDn)}");

    private TemplateRenderer() {}

    public static Rendered render(Template t, String name, String domain) {
        return render(t, name, domain, null);
    }

    /**
     * {@code baseDomain} je bazna domena klastera; iz nje nastaje {@code ${baseDn}} (apps.example.hr postaje
     * dc=apps,dc=example,dc=hr). Bez nje predložak ne smije koristiti {@code ${baseDn}}.
     */
    public static Rendered render(Template t, String name, String domain, String baseDomain) {
        // SecureRandom po pozivu, ne u polju: native image ne dopušta statičku instancu (vidi SessionStore)
        return render(t, name, domain, baseDomain, new SecureRandom());
    }

    static Rendered render(Template t, String name, String domain, String baseDomain, SecureRandom random) {
        ServiceName.validate(name);
        if (domain != null && !ComposeValidator.isValidDomain(domain)) {
            throw new IllegalArgumentException("Neispravna domena: " + domain);
        }
        if (t.internal() && domain != null) {
            throw new IllegalArgumentException("Predložak " + t.id() + " je interni servis i nema domenu");
        }
        if (t.expose() != null && domain == null && !t.internal()) {
            throw new IllegalArgumentException("Predložak " + t.id() + " ima izloženi kontejner, pa treba domenu");
        }

        Map<String, String> values = new HashMap<>();
        values.put("name", name);
        if (baseDomain != null) {
            if (!ComposeValidator.isValidDomain(baseDomain)) {
                throw new IllegalArgumentException("Neispravna bazna domena: " + baseDomain);
            }
            values.put("baseDn", baseDn(baseDomain));
        }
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
                null).withInternal(t.internal());
        List<Template.PostInstall> post = t.postInstall().stream()
                .map(p -> new Template.PostInstall(p.container(), p.user(),
                        p.command().stream().map(a -> substitute(a, values, t.id())).toList()))
                .toList();
        return new Rendered(compose.getBytes(StandardCharsets.UTF_8), new EnvFile(entries), spec, post);
    }

    /**
     * {@code postInstall} predloška kao sh skripte za {@link ServiceDeployer#postInstall}: {@code ${domain}},
     * {@code ${name}} i {@code ${baseDn}} zamijenjeni su vrijednostima, a tajna je {@code "$KLJUČ"} (env ključ s
     * vrijednošću {@code ${secret:KEY}}, vidi {@link Template#secretEnvKeys}), pa vrijednost tajne nije ni u skripti
     * ni u naredbenom retku na nodeu. Svaki argument je citiran; skripta završava s {@code exec} naredbe.
     */
    public static List<ServiceDeployer.ExecStep> postInstallSteps(Template t, String name, String domain,
            String baseDomain) {
        Map<String, String> values = new HashMap<>();
        values.put("name", name);
        if (domain != null) {
            values.put("domain", domain);
        }
        if (baseDomain != null) {
            values.put("baseDn", baseDn(baseDomain));
        }
        Map<String, String> envKeys = Template.secretEnvKeys(t.env());
        List<ServiceDeployer.ExecStep> out = new ArrayList<>();
        for (Template.PostInstall p : t.postInstall()) {
            StringBuilder script = new StringBuilder("exec");
            for (String arg : p.command()) {
                script.append(' ').append(shellWord(arg, values, envKeys, t.id()));
            }
            out.add(new ServiceDeployer.ExecStep(p.container(), p.user(), script.toString()));
        }
        return out;
    }

    /** Jedan argument: doslovni dijelovi citirani, tajne kao {@code "$KLJUČ"}. */
    private static String shellWord(String arg, Map<String, String> values, Map<String, String> envKeys,
            String templateId) {
        Matcher m = Template.SECRET_REF.matcher(arg);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String literal = substitute(arg.substring(last, m.start()), values, templateId);
            if (!literal.isEmpty()) {
                out.append(ComposeCmd.quote(literal));
            }
            String key = envKeys.get(m.group(1));
            if (key == null) {
                throw new IllegalArgumentException("Predložak " + templateId + ": tajna " + m.group(1)
                        + " iz postInstall nije zaseban env ključ");
            }
            out.append("\"$").append(key).append('"');
            last = m.end();
        }
        String tail = substitute(arg.substring(last), values, templateId);
        if (!tail.isEmpty() || out.isEmpty()) {
            out.append(ComposeCmd.quote(tail));
        }
        return out.toString();
    }

    /** {@code apps.example.hr} u {@code dc=apps,dc=example,dc=hr}. */
    static String baseDn(String baseDomain) {
        return Arrays.stream(baseDomain.split("\\.")).map(l -> "dc=" + l).collect(Collectors.joining(","));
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
