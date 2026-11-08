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

    private static final String URL_PROPERTY = "quarkus.datasource.jdbc.url";
    private static final String PREFIX = "jdbc:sqlite:";

    @Override
    public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
        ConfigValue value = context.proceed(name);
        if (URL_PROPERTY.equals(name) && value != null && value.getValue() != null
                && value.getValue().startsWith(PREFIX)) {
            String file = value.getValue().substring(PREFIX.length());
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
        }
        return value;
    }
}
