package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Svaka metoda resursa (klasa s {@code @Path} u {@code net.slavus.spaas}, i naslijeđene metode) ima točno jednu od
 * {@link Requires}, {@link AnyUser} ili {@link Public}; novi endpoint bez zadanih prava ruši ovaj test. {@link Public}
 * je dopušten samo za korake prijave, webhook gita i javne podatke stranice prijave. {@link EndpointPolicies} (što filtar stvarno koristi, bez
 * refleksije) mora biti točno ono što kažu anotacije.
 */
public class EndpointCoverageTest {

    /** Klasa#metoda koje smiju biti bez sesije (i koje {@code SessionFilter} propušta). */
    static final Set<String> PUBLIC_ALLOWED = Set.of(
            "net.slavus.spaas.auth.AuthResource#login",
            "net.slavus.spaas.auth.AuthResource#totp",
            "net.slavus.spaas.auth.AuthResource#enroll",
            "net.slavus.spaas.sync.WebhookResource#receive",
            // stranica prijave: zadani jezik klastera (i od Taska 11 način postavljanja), ništa osjetljivo
            "net.slavus.spaas.api.PublicResource#info",
            // čarobnjak postavljanja (Task 11): vlastiti jednokratni token, 404 kad postavljanje nije potrebno
            "net.slavus.spaas.setup.SetupResource#info",
            "net.slavus.spaas.setup.SetupResource#probe",
            "net.slavus.spaas.setup.SetupResource#setup");

    static final java.nio.file.Path SOURCE = java.nio.file.Path.of(
            "src/main/java/net/slavus/spaas/rbac/EndpointPolicies.java");
    static final java.nio.file.Path GENERATED = java.nio.file.Path.of("target/EndpointPolicies.java");

    /** Metoda resursa: {@code type} je klasa s {@code @Path} (i kad je metoda naslijeđena). */
    public record Endpoint(Class<?> type, Method method) {
        String id() {
            return type.getName() + "#" + method.getName();
        }

        String key() {
            return EndpointPolicies.key(type, method.getName(), method.getParameterTypes());
        }
    }

    public static List<Class<?>> resourceClasses() throws IOException, ClassNotFoundException {
        java.nio.file.Path root;
        try {
            root = java.nio.file.Path.of(Requires.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        // failsafe (IT) stavlja na classpath jar projekta, a ne target/classes
        if (Files.isRegularFile(root)) root = java.nio.file.FileSystems.newFileSystem(root).getPath("/");
        List<Class<?>> out = new ArrayList<>();
        try (Stream<java.nio.file.Path> files = Files.walk(root.resolve("net/slavus/spaas"))) {
            for (java.nio.file.Path f : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                String name = root.relativize(f).toString().replace('/', '.').replace('\\', '.');
                name = name.substring(0, name.length() - ".class".length());
                Class<?> c = Class.forName(name, false, EndpointCoverageTest.class.getClassLoader());
                if (c.isAnnotationPresent(Path.class) && !c.isInterface() && !Modifier.isAbstract(c.getModifiers())) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** Deklarirane i naslijeđene (nadklase, sučelja) metode; JAX-RS anotacije se nasljeđuju s nadmetode. */
    public static List<Endpoint> endpoints() throws Exception {
        List<Endpoint> out = new ArrayList<>();
        for (Class<?> c : resourceClasses()) {
            Map<String, Method> bySignature = new LinkedHashMap<>();
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                for (Method m : k.getDeclaredMethods()) {
                    if (!m.isSynthetic() && !m.isBridge()) {
                        bySignature.putIfAbsent(signature(m), m);
                    }
                }
            }
            for (Method m : c.getMethods()) {
                if (m.getDeclaringClass() != Object.class && !m.isSynthetic() && !m.isBridge()) {
                    bySignature.putIfAbsent(signature(m), m);
                }
            }
            for (Method m : bySignature.values()) {
                if (httpMethod(c, m) != null || find(c, m, Path.class) != null) {
                    out.add(new Endpoint(c, m));
                }
            }
        }
        return out;
    }

    private static String signature(Method m) {
        return m.getName() + Arrays.toString(m.getParameterTypes());
    }

    /** Anotacija s metode ili iste metode u nadklasi ili sučelju. */
    public static <A extends Annotation> A find(Class<?> type, Method m, Class<A> a) {
        for (Method candidate : hierarchy(type, m)) {
            A found = candidate.getAnnotation(a);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static List<Method> hierarchy(Class<?> type, Method m) {
        List<Method> out = new ArrayList<>();
        List<Class<?>> todo = new ArrayList<>(List.of(type));
        Set<Class<?>> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            Class<?> k = todo.removeFirst();
            if (k == null || k == Object.class || !seen.add(k)) continue;
            try {
                out.add(k.getDeclaredMethod(m.getName(), m.getParameterTypes()));
            } catch (NoSuchMethodException e) {
                // nema je na ovoj razini
            }
            todo.add(k.getSuperclass());
            todo.addAll(Arrays.asList(k.getInterfaces()));
        }
        return out;
    }

    public static String httpMethod(Class<?> type, Method m) {
        for (Method candidate : hierarchy(type, m)) {
            for (Annotation a : candidate.getAnnotations()) {
                HttpMethod h = a.annotationType().getAnnotation(HttpMethod.class);
                if (h != null) {
                    return h.value();
                }
            }
        }
        return null;
    }

    static String httpMethod(Endpoint e) {
        return httpMethod(e.type(), e.method());
    }

    @Test
    void everyResourceMethodHasPolicy() throws Exception {
        List<Endpoint> all = endpoints();
        // skeniranje mora naći sve resurse, inače bi test prošao bez ijedne provjere
        assertTrue(all.size() >= 140, "premalo endpointa: " + all.size());
        Set<String> classes = new TreeSet<>();
        all.forEach(e -> classes.add(e.type().getSimpleName()));
        assertTrue(classes.containsAll(Set.of("ServiceResource", "BackupResource", "NodeResource", "AuthResource",
                "WebhookResource", "AuditResource")), classes.toString());

        List<String> problems = new ArrayList<>();
        for (Endpoint e : all) {
            Method m = e.method();
            if (httpMethod(e) == null) {
                problems.add(e.id() + ": @Path bez HTTP metode (sub-resource locator zaobilazi provjeru)");
                continue;
            }
            Requires r = find(e.type(), m, Requires.class);
            int n = (r != null ? 1 : 0) + (find(e.type(), m, AnyUser.class) != null ? 1 : 0)
                    + (find(e.type(), m, Public.class) != null ? 1 : 0);
            if (n != 1) {
                problems.add(e.id() + ": " + (n == 0 ? "nema" : "ima više") + " od @Requires/@AnyUser/@Public");
                continue;
            }
            if (find(e.type(), m, Public.class) != null && !PUBLIC_ALLOWED.contains(e.id())) {
                problems.add(e.id() + ": @Public nije na popisu dopuštenih");
            }
            if (r != null) {
                if (r.value().length == 0) {
                    problems.add(e.id() + ": @Requires bez prava");
                }
                if (r.scope() == Requires.Target.SERVICE) {
                    boolean param = false;
                    for (Parameter p : m.getParameters()) {
                        PathParam pp = p.getAnnotation(PathParam.class);
                        param |= pp != null && pp.value().equals(r.param());
                    }
                    if (!param) {
                        problems.add(e.id() + ": SERVICE bez path parametra " + r.param());
                    }
                    for (Perm p : r.value()) {
                        if (p.clusterOnly()) {
                            problems.add(e.id() + ": " + p.id() + " vrijedi samo na klasteru, ne na servisu");
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void publicOnlyLoginAndWebhook() throws Exception {
        Set<String> pub = new TreeSet<>();
        for (Endpoint e : endpoints()) {
            if (find(e.type(), e.method(), Public.class) != null) {
                pub.add(e.id());
            }
        }
        assertEquals(new TreeSet<>(PUBLIC_ALLOWED), pub);
    }

    /**
     * Filtar čita pravila iz {@link EndpointPolicies} (bez refleksije, za native). Ta datoteka mora biti točno
     * generirana iz anotacija; kad nije, test zapisuje ispravnu u {@link #GENERATED} i puca.
     */
    @Test
    void policyRegistryMatchesAnnotations() throws Exception {
        String expected = generate(endpoints());
        String actual = Files.readString(SOURCE, StandardCharsets.UTF_8);
        if (!expected.equals(actual)) {
            Files.writeString(GENERATED, expected, StandardCharsets.UTF_8);
            fail(SOURCE + " ne odgovara anotacijama; novi sadržaj je u " + GENERATED.toAbsolutePath()
                    + " (kopiraj ga preko izvora)");
        }
        // i u vrijeme izvođenja: svaki endpoint ima pravilo pod ključem koji filtar računa iz SimpleResourceInfo
        for (Endpoint e : endpoints()) {
            assertTrue(EndpointPolicies.of(e.key()).isPresent(), e.key());
        }
    }

    /** Native image: filtar ne smije čitati anotacije refleksijom (ResourceInfo traži registraciju klasa). */
    @Test
    void filterUsesOnlySimpleResourceInfo() throws Exception {
        String filter = Files.readString(java.nio.file.Path.of(
                "src/main/java/net/slavus/spaas/rbac/AuthorizationFilter.java"), StandardCharsets.UTF_8);
        for (String forbidden : List.of("getResourceMethod", "jakarta.ws.rs.container.ResourceInfo",
                "getAnnotation", "java.lang.reflect")) {
            assertTrue(!filter.contains(forbidden), "AuthorizationFilter koristi " + forbidden);
        }
        assertTrue(filter.contains("SimpleResourceInfo") && filter.contains("EndpointPolicies.of"));
    }

    static String generate(List<Endpoint> endpoints) {
        Map<String, String> lines = new TreeMap<>();
        for (Endpoint e : endpoints) {
            Method m = e.method();
            String policy;
            Requires r = find(e.type(), m, Requires.class);
            if (r != null) {
                policy = "Policy.requires(Requires.Target." + r.scope().name() + ", \"" + r.param() + "\", "
                        + Arrays.stream(r.value()).map(p -> "Perm." + p.name()).collect(Collectors.joining(", "))
                        + ")";
            } else if (find(e.type(), m, AnyUser.class) != null) {
                policy = "Policy.anyUser()";
            } else if (find(e.type(), m, Public.class) != null) {
                policy = "Policy.open()";
            } else {
                continue; // bez anotacije: bez pravila (filtar odbija), a test iznad puca
            }
            lines.put(e.key(), "        put(\"" + e.key() + "\",\n                " + policy + ");\n");
        }
        StringBuilder out = new StringBuilder();
        out.append("""
                package net.slavus.spaas.rbac;

                import java.util.Arrays;
                import java.util.HashMap;
                import java.util.Map;
                import java.util.Optional;
                import java.util.stream.Collectors;

                /**
                 * Pravila metoda resursa za {@link AuthorizationFilter}, bez refleksije u vrijeme izvođenja (native image).
                 * GENERIRANO iz anotacija {@link Requires}, {@link AnyUser} i {@link Public}: {@code EndpointCoverageTest} puca
                 * kad se razlikuje i zapisuje novi sadržaj u {@code target/EndpointPolicies.java}. Ne uređivati ručno.
                 */
                public final class EndpointPolicies {

                    private static final Map<String, Policy> POLICIES = new HashMap<>();

                    static {
                """);
        lines.values().forEach(out::append);
        out.append("""
                    }

                    private EndpointPolicies() {}

                    private static void put(String key, Policy policy) {
                        if (POLICIES.put(key, policy) != null) {
                            throw new IllegalStateException("Dvostruko pravilo za " + key);
                        }
                    }

                    /** Pravilo metode; prazno znači da metoda nema pravila (filtar je odbija). */
                    public static Optional<Policy> of(String key) {
                        return Optional.ofNullable(POLICIES.get(key));
                    }

                    /** Ključ metode: klasa resursa, ime i tipovi parametara (razlikuje preopterećene metode). */
                    public static String key(Class<?> type, String method, Class<?>[] params) {
                        return type.getName() + "#" + method + "(" + (params == null ? ""
                                : Arrays.stream(params).map(Class::getName).collect(Collectors.joining(","))) + ")";
                    }
                }
                """);
        return out.toString();
    }
}
