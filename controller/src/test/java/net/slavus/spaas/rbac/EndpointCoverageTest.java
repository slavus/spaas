package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Svaka metoda resursa (klasa s {@code @Path} u {@code net.slavus.spaas}) ima točno jednu od {@link Requires},
 * {@link AnyUser} ili {@link Public}; novi endpoint bez zadanih prava ruši ovaj test. {@link Public} je dopušten samo
 * za korake prijave i webhook gita.
 */
class EndpointCoverageTest {

    /** Klasa#metoda koje smiju biti bez sesije (i koje {@code SessionFilter} propušta). */
    static final Set<String> PUBLIC_ALLOWED = Set.of(
            "net.slavus.spaas.auth.AuthResource#login",
            "net.slavus.spaas.auth.AuthResource#totp",
            "net.slavus.spaas.auth.AuthResource#enroll",
            "net.slavus.spaas.sync.WebhookResource#receive");

    record Endpoint(Class<?> type, Method method) {
        String id() {
            return type.getName() + "#" + method.getName();
        }
    }

    static List<Class<?>> resourceClasses() throws IOException, ClassNotFoundException {
        java.nio.file.Path root;
        try {
            root = java.nio.file.Path.of(Requires.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        List<Class<?>> out = new ArrayList<>();
        try (Stream<java.nio.file.Path> files = Files.walk(root.resolve("net/slavus/spaas"))) {
            for (java.nio.file.Path f : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                String name = root.relativize(f).toString().replace('/', '.').replace('\\', '.');
                name = name.substring(0, name.length() - ".class".length());
                Class<?> c = Class.forName(name, false, EndpointCoverageTest.class.getClassLoader());
                if (c.isAnnotationPresent(Path.class)) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    static List<Endpoint> endpoints() throws Exception {
        List<Endpoint> out = new ArrayList<>();
        for (Class<?> c : resourceClasses()) {
            for (Method m : c.getDeclaredMethods()) {
                if (httpMethod(m) != null || m.isAnnotationPresent(Path.class)) {
                    out.add(new Endpoint(c, m));
                }
            }
        }
        return out;
    }

    static String httpMethod(Method m) {
        for (Annotation a : m.getAnnotations()) {
            HttpMethod h = a.annotationType().getAnnotation(HttpMethod.class);
            if (h != null) {
                return h.value();
            }
        }
        return null;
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
            if (httpMethod(m) == null) {
                problems.add(e.id() + ": @Path bez HTTP metode (sub-resource locator zaobilazi provjeru)");
                continue;
            }
            int n = (m.isAnnotationPresent(Requires.class) ? 1 : 0) + (m.isAnnotationPresent(AnyUser.class) ? 1 : 0)
                    + (m.isAnnotationPresent(Public.class) ? 1 : 0);
            if (n != 1) {
                problems.add(e.id() + ": " + (n == 0 ? "nema" : "ima više") + " od @Requires/@AnyUser/@Public");
                continue;
            }
            if (m.isAnnotationPresent(Public.class) && !PUBLIC_ALLOWED.contains(e.id())) {
                problems.add(e.id() + ": @Public nije na popisu dopuštenih");
            }
            Requires r = m.getAnnotation(Requires.class);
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
            if (e.method().isAnnotationPresent(Public.class)) {
                pub.add(e.id());
            }
        }
        assertEquals(new TreeSet<>(PUBLIC_ALLOWED), pub);
    }
}
