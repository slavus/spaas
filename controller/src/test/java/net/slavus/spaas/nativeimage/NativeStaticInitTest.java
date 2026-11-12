package net.slavus.spaas.nativeimage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Quarkus inicijalizira klase aplikacije pri buildu native imagea, pa statičko polje s {@code Random} ili
 * {@code SecureRandom} završi u imageu sa zapečenim sjemenom, a native-image build to odbija. Takvo polje smije biti samo
 * u klasi koja je u {@code --initialize-at-run-time} ({@code quarkus.native.additional-build-args}).
 */
class NativeStaticInitTest {

    /**
     * Tipovi koje native-image ne smije naći u heapu imagea: nasumični generatori (zapečeno sjeme), niti i izvršitelji
     * (pokrenuta nit) i TLS/HTTP klijenti (drže {@code SecureRandom}).
     */
    static final List<Class<?>> FORBIDDEN = List.of(java.util.Random.class, SplittableRandom.class, Thread.class,
            java.util.concurrent.Executor.class, java.util.Timer.class, javax.net.ssl.SSLContext.class,
            java.net.http.HttpClient.class, java.security.KeyPairGenerator.class, javax.crypto.KeyGenerator.class);

    @Test
    void noStaticRandomInBuildTimeClasses() throws IOException {
        Set<String> runtime = runtimeInitialized();
        assertTrue(runtime.contains("net.slavus.spaas.auth.PasswordHasher"), String.valueOf(runtime));
        List<String> problems = new ArrayList<>();
        for (Class<?> c : JsonTypeScan.allClasses()) {
            if (runtimeInit(c.getName(), runtime)) continue;
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && FORBIDDEN.stream().anyMatch(t -> t.isAssignableFrom(
                        f.getType()))) {
                    problems.add(c.getName() + "." + f.getName() + " (" + f.getType().getSimpleName() + ")");
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    /** Klase i paketi iz {@code --initialize-at-run-time=...} u {@code application.properties}. */
    static Set<String> runtimeInitialized() throws IOException {
        Properties p = new Properties();
        try (InputStream in = NativeStaticInitTest.class.getResourceAsStream("/application.properties")) {
            p.load(in);
        }
        return Arrays.stream(p.getProperty("quarkus.native.additional-build-args", "").split(","))
                .map(String::strip).filter(a -> a.startsWith("--initialize-at-run-time="))
                .flatMap(a -> Arrays.stream(a.substring("--initialize-at-run-time=".length()).split(",")))
                .collect(Collectors.toSet());
    }

    private static boolean runtimeInit(String className, Set<String> runtime) {
        for (String r : runtime) {
            if (className.equals(r) || className.startsWith(r + ".") || className.startsWith(r + "$")) return true;
        }
        return false;
    }
}
