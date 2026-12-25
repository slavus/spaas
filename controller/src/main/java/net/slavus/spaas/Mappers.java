package net.slavus.spaas;

import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.util.StringQuotingChecker;

/**
 * Samostalni Jackson mapperi (izvan onoga koji daje Quarkus) s ponašanjem Jacksona 2: nepoznati ključevi su greška,
 * svojstva u redoslijedu deklaracije (ne abecedno), enumi po {@code name()}, null za primitivni tip je 0/false.
 * Jackson 3 je te zadane vrijednosti promijenio; ovako YAML u repou i JSON sa servera ostaju isti kao prije.
 */
public final class Mappers {

    private Mappers() {}

    /** Builder JSON mappera s postavkama Jacksona 2. */
    public static JsonMapper.Builder jsonBuilder() {
        return JsonMapper.builder().configureForJackson2();
    }

    /** JSON mapper s postavkama Jacksona 2. */
    public static JsonMapper json() {
        return jsonBuilder().build();
    }

    /** Builder YAML mappera s postavkama Jacksona 2. */
    public static YAMLMapper.Builder yamlBuilder() {
        return YAMLMapper.builder(YAMLFactory.builder().stringQuotingChecker(new Jackson2Quoting()).build())
                .configureForJackson2();
    }

    /**
     * Uz {@code MINIMIZE_QUOTES}: niz znamenki s vodećom nulom ({@code 0644}, {@code 007}) ide u navodnike, kao sa
     * SnakeYAML 1.x u Jacksonu 2. snakeyaml-engine (YAML 1.2) ga piše bez navodnika, a YAML 1.1 čitači (Docker
     * Compose, PyYAML) bi ga pročitali kao oktalni broj umjesto stringa.
     */
    static final class Jackson2Quoting extends StringQuotingChecker.Default {
        private static final long serialVersionUID = 1L;
        private static final Pattern LEADING_ZERO_DIGITS = Pattern.compile("0[0-9]+");

        @Override
        public boolean needToQuoteName(String name) {
            return super.needToQuoteName(name) || LEADING_ZERO_DIGITS.matcher(name).matches();
        }

        @Override
        public boolean needToQuoteValue(String value) {
            return super.needToQuoteValue(value) || LEADING_ZERO_DIGITS.matcher(value).matches();
        }
    }

    /** YAML mapper s postavkama Jacksona 2. */
    public static YAMLMapper yaml() {
        return yamlBuilder().build();
    }
}
