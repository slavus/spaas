package net.slavus.spaas.nativeimage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.NativeReflection;
import net.slavus.spaas.rbac.EndpointCoverageTest;
import net.slavus.spaas.rbac.EndpointCoverageTest.Endpoint;
import org.junit.jupiter.api.Test;

/**
 * Native image vidi samo registrirane tipove: Quarkus REST sam registrira tipove koje metode resursa primaju i vraćaju,
 * a sve ostalo što Jackson čita ili piše refleksijom (ugniježđeni tipovi, vrijednosti {@code Map<String, Object>}
 * odgovora, YAML repoa, JSON u SQLiteu, tijela webhooka) mora biti u {@link NativeReflection} ili imati vlastiti
 * {@code @RegisterForReflection}. Bez toga native vraća prazan objekt ili 500, a JVM testovi to ne vide.
 */
class NativeReflectionCoverageTest {

    private static final List<Class<?>> ALL = JsonTypeScan.allClasses();
    private static final Set<Class<?>> REGISTERED = JsonTypeScan.registered(ALL);

    /** Recordi i enumi dohvatljivi iz metoda resursa (tipovi, generici, vrijednosti mapa koje resursi grade). */
    @Test
    void everyJsonTypeRegistered() throws Exception {
        List<Endpoint> endpoints = EndpointCoverageTest.endpoints();
        assertTrue(endpoints.size() >= 140, "premalo endpointa: " + endpoints.size());
        Set<Class<?>> direct = new HashSet<>();
        JsonTypeScan.Reach reach = new JsonTypeScan.Reach();
        for (Endpoint e : endpoints) {
            Method m = e.method();
            String at = e.type().getSimpleName() + "#" + m.getName();
            reach.root(m.getGenericReturnType(), at + " → odgovor");
            direct.add(raw(m.getGenericReturnType()));
            for (int i = 0; i < m.getParameterCount(); i++) {
                if (jaxRsAnnotated(m.getParameterAnnotations()[i])) continue;
                Type t = m.getGenericParameterTypes()[i];
                reach.root(t, at + " → tijelo");
                direct.add(raw(t));
            }
        }
        Set<Class<?>> resources = new HashSet<>();
        endpoints.forEach(e -> resources.add(e.type()));
        JsonTypeScan.Reach fromMaps = new JsonTypeScan.Reach();
        for (Class<?> r : resources) {
            for (JsonTypeScan.Root root : JsonTypeScan.sinkValues(r, JsonTypeScan.RESPONSE_VALUES)) {
                reach.root(root.type(), root.path());
                fromMaps.root(root.type(), root.path());
            }
        }
        // npr. Map.of("steps", p.steps(), ...) u BackupResource#restorePlan, ClusterKeys u ClusterResource#result
        assertTrue(fromMaps.found.size() >= 5, "vrijednosti mapa odgovora: " + fromMaps.found);
        // skeniranje mora naći i ugniježđene tipove, SSE događaje i vrijednosti mapa, inače ništa ne provjerava
        Set<String> names = new HashSet<>();
        reach.found.keySet().forEach(c -> names.add(c.getName()));
        for (String expected : List.of("net.slavus.spaas.api.dto.ServiceDetail",
                "net.slavus.spaas.api.dto.ServiceDetail$ActiveJob", "net.slavus.spaas.logs.LogEvent",
                "net.slavus.spaas.rbac.Scope$Cluster")) {
            assertTrue(names.contains(expected), "skeniranje nije našlo " + expected);
        }
        assertEquals(List.of(), missing(reach.found, direct));
        // nezapečaćeno sučelje ili apstraktna klasa u JSON-u: Jackson piše podtip koji ovaj test ne vidi
        assertEquals(Map.of(), reach.opaque);
    }

    /**
     * Tipovi koje Jackson čita iz YAML-a repoa ({@code RepoYaml}: {@code ClusterConfig}, {@code NodeConfig},
     * {@code ServiceSpec}, profili, {@code monitoring.yml}, {@code rbac.yml}...) i ostalog JSON-a ({@code X.class} i
     * {@code TypeReference}), i sve što piše ({@code writeValueAsString}, {@code RepoYaml.write}).
     */
    @Test
    void repoYamlTypesRegistered() {
        JsonTypeScan.Reach reach = new JsonTypeScan.Reach();
        for (Class<?> c : ALL) {
            for (JsonTypeScan.Root root : JsonTypeScan.readTargets(c)) reach.root(root.type(), root.path());
            for (JsonTypeScan.Root root : JsonTypeScan.sinkValues(c, JsonTypeScan.JACKSON_WRITES)) {
                reach.root(root.type(), root.path());
            }
            if (c.getSuperclass() == com.fasterxml.jackson.core.type.TypeReference.class
                    && c.getGenericSuperclass() instanceof ParameterizedType p) {
                reach.root(p.getActualTypeArguments()[0], c.getName() + " (TypeReference)");
            }
        }
        Set<String> names = new HashSet<>();
        reach.found.keySet().forEach(c -> names.add(c.getName()));
        for (String expected : List.of("net.slavus.spaas.repo.ClusterConfig", "net.slavus.spaas.repo.NodeConfig",
                "net.slavus.spaas.repo.ServiceSpec", "net.slavus.spaas.provision.Profile",
                "net.slavus.spaas.metrics.MonitoringYaml$FileDto", "net.slavus.spaas.rbac.RbacYaml$FileDto")) {
            assertTrue(names.contains(expected), "skeniranje nije našlo " + expected);
        }
        assertEquals(List.of(), missing(reach.found, Set.of()));
        assertEquals(Map.of(), reach.opaque);
    }

    /** Recordi, enumi i konkretne klase koje nisu registrirane, s putom do njih. */
    private static List<String> missing(Map<Class<?>, String> found, Set<Class<?>> direct) {
        List<String> out = new ArrayList<>();
        found.forEach((c, path) -> {
            boolean data = c.isRecord() || c.isEnum()
                    || (!c.isInterface() && !Modifier.isAbstract(c.getModifiers()) && !c.isAnonymousClass());
            // konstanta enuma s tijelom je podklasa enuma; registrira se enum
            boolean enumConstant = c.getSuperclass() != null && c.getSuperclass().isEnum();
            if (data && !enumConstant && !REGISTERED.contains(c) && !direct.contains(c)) {
                out.add(c.getName() + " nije u NativeReflection: " + path);
            }
        });
        out.sort(null);
        return out;
    }

    private static boolean jaxRsAnnotated(Annotation[] annotations) {
        for (Annotation a : annotations) {
            String p = a.annotationType().getPackageName();
            if (p.startsWith("jakarta.ws.rs") || p.startsWith("org.jboss.resteasy")) return true;
        }
        return false;
    }

    private static Class<?> raw(Type t) {
        if (t instanceof Class<?> c) return c;
        if (t instanceof ParameterizedType p) return (Class<?>) p.getRawType();
        return Object.class;
    }
}
