package net.slavus.spaas.auth;

import io.smallrye.config.ConfigSourceInterceptor;
import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * SQLite ne stvara direktorij: prije nego datasource i Flyway pročitaju JDBC URL,
 * osigurava da direktorij baze postoji (mkdir -p).
 */
public class StateDirConfigInterceptor implements ConfigSourceInterceptor {

    /** Glavna baza i baza metrika ({@code metrics.db}). */
    private static final java.util.Set<String> URL_PROPERTIES =
            java.util.Set.of("quarkus.datasource.jdbc.url", "quarkus.datasource.metricsdb.jdbc.url");
    private static final String PREFIX = "jdbc:sqlite:";
    private static final String METRICS_URL = "quarkus.datasource.metricsdb.jdbc.url";
    /** Baze metrika već provjerene u ovom procesu ({@code MetricsDb.quarantineIfCorrupt}). */
    private static final java.util.Set<String> CHECKED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Override
    public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
        ConfigValue value = context.proceed(name);
        if (URL_PROPERTIES.contains(name) && value != null && value.getValue() != null
                && value.getValue().startsWith(PREFIX)) {
            String file = expand(context, value.getValue().substring(PREFIX.length()));
            if (file == null) {
                return value;
            }
            int q = file.indexOf('?');
            if (q >= 0) {
                file = file.substring(0, q);
            }
            Path parent = Path.of(file).toAbsolutePath().getParent();
            if (parent != null) {
                try {
                    Files.createDirectories(parent);
                } catch (IOException | RuntimeException e) {
                    // neuspjeh (npr. build okolina bez prava) ne smije rušiti čitanje konfiguracije;
                    // stvarna greška pojavit će se pri otvaranju baze
                }
            }
            // pokvarena baza metrika ne smije spriječiti pokretanje (Flyway): jednom po datoteci, prije prvog spoja
            if (name.equals(METRICS_URL) && CHECKED.add(Path.of(file).toAbsolutePath().toString())) {
                try {
                    net.slavus.spaas.metrics.MetricsDb.quarantineIfCorrupt(Path.of(file).toAbsolutePath());
                } catch (RuntimeException e) {
                    // provjera nije uspjela: pokretanje ide dalje kao prije
                }
            }
        }
        return value;
    }

    /** Izraze {@code ${ime}} (npr. {@code ${spaas.state-dir}}) zamjenjuje vrijednošću; null kad neki nije poznat. */
    private static String expand(ConfigSourceInterceptorContext context, String s) {
        java.util.regex.Matcher m = EXPR.matcher(s);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            ConfigValue v = context.restart(m.group(1));
            if (v == null || v.getValue() == null || v.getValue().contains("${")) return null;
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(v.getValue()));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static final java.util.regex.Pattern EXPR = java.util.regex.Pattern.compile("\\$\\{([^}:]+)}");
}
