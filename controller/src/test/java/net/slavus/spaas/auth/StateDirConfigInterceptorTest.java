package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StateDirConfigInterceptorTest {

    @TempDir
    Path tmp;

    /** URL s neraspisanim izrazom (kao u application.properties) stvara pravi direktorij, ne doslovni ${...}. */
    @Test
    void expressionInUrlUsesResolvedStateDir() {
        Path state = tmp.resolve("state");
        Map<String, String> props = Map.of(
                "spaas.state-dir", state.toString(),
                "quarkus.datasource.jdbc.url", "jdbc:sqlite:${spaas.state-dir}/spaas.db");
        ConfigSourceInterceptorContext ctx = new ConfigSourceInterceptorContext() {
            @Override
            public ConfigValue proceed(String name) {
                String v = props.get(name);
                return v == null ? null : ConfigValue.builder().withName(name).withValue(v).build();
            }

            @Override
            public ConfigValue restart(String name) {
                return proceed(name);
            }

            @Override
            public Iterator<String> iterateNames() {
                return props.keySet().iterator();
            }
        };
        String cwd = System.getProperty("user.dir");
        new StateDirConfigInterceptor().getValue(ctx, "quarkus.datasource.jdbc.url");
        assertTrue(Files.isDirectory(state));
        assertFalse(Files.exists(Path.of(cwd, "${spaas.state-dir}")), "doslovni direktorij ${spaas.state-dir}");
    }
}
