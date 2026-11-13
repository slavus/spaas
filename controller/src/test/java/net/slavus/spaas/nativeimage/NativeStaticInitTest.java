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

    /**
     * Objekt u statičkom polju klase iz builda ide u heap imagea, a njegov tip (ni nadtip) ne smije biti iz paketa koji
     * se inicijalizira u runtimeu (JGit, MINA, Jagged, UnboundID, BouncyCastle): native-image to odbija. Primjer je
     * anonimni JGit {@code CredentialsProvider} u statičkom polju. Provjerava se deklarirani tip i stvarna klasa
     * vrijednosti.
     */
    @Test
    void noRuntimeInitTypesInStaticFields() throws IOException {
        Set<String> runtime = runtimeInitialized();
        List<String> problems = new ArrayList<>();
        for (Class<?> c : JsonTypeScan.allClasses()) {
            if (runtimeInit(c.getName(), runtime)) continue;
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                String bad = runtimeType(f.getType(), runtime);
                if (bad == null) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v != null) bad = reachable(v, runtime, 0, java.util.Collections.newSetFromMap(
                                new java.util.IdentityHashMap<>()));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                        // klasa se u testu ne može inicijalizirati: ostaje provjera deklariranog tipa
                    }
                }
                if (bad != null) problems.add(c.getName() + "." + f.getName() + " (" + bad + ")");
            }
        }
        assertEquals(List.of(), problems);
    }

    /** Objekt i ono što drži (polja, elementi kolekcija; do dubine 4) bez tipa iz runtime paketa; inače ime tipa. */
    private static String reachable(Object v, Set<String> runtime, int depth, Set<Object> seen) {
        if (v == null || depth > 4 || !seen.add(v) || v instanceof String || v instanceof Number
                || v instanceof Class<?> || v instanceof Enum<?> e && e.getDeclaringClass().getName().startsWith("java.")) {
            return null;
        }
        String bad = runtimeType(v.getClass(), runtime);
        if (bad == null && FORBIDDEN.stream().anyMatch(t -> t.isInstance(v))) bad = v.getClass().getName();
        if (bad != null) return bad;
        if (v instanceof java.util.Map<?, ?> m) {
            for (var en : m.entrySet()) {
                bad = reachable(en.getKey(), runtime, depth + 1, seen);
                if (bad == null) bad = reachable(en.getValue(), runtime, depth + 1, seen);
                if (bad != null) return bad;
            }
            return null;
        }
        if (v instanceof Iterable<?> it) {
            for (Object o : it) {
                bad = reachable(o, runtime, depth + 1, seen);
                if (bad != null) return bad;
            }
            return null;
        }
        if (v.getClass().isArray()) {
            if (v.getClass().getComponentType().isPrimitive()) return null;
            for (Object o : (Object[]) v) {
                bad = reachable(o, runtime, depth + 1, seen);
                if (bad != null) return bad;
            }
            return null;
        }
        if (!v.getClass().getName().startsWith(JsonTypeScan.PKG)) return null;
        for (Class<?> k = v.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    bad = reachable(f.get(v), runtime, depth + 1, seen);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    bad = null;
                }
                if (bad != null) return bad;
            }
        }
        return null;
    }

    /** Ime tipa iz hijerarhije (klasa, nadklase, sučelja) koji je u runtime paketu, ili null. */
    private static String runtimeType(Class<?> type, Set<String> runtime) {
        List<Class<?>> todo = new ArrayList<>(List.of(type));
        Set<Class<?>> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            Class<?> k = todo.removeFirst();
            if (k == null || !seen.add(k)) continue;
            if (runtimeInit(k.getName(), runtime)) return k.getName();
            todo.add(k.getSuperclass());
            todo.addAll(Arrays.asList(k.getInterfaces()));
        }
        return null;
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
