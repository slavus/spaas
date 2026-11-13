package net.slavus.spaas.nativeimage;

import static org.junit.jupiter.api.Assertions.fail;

import jakarta.ws.rs.Path;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.TreeSet;
import net.slavus.spaas.rbac.EndpointCoverageTest;
import net.slavus.spaas.rbac.EndpointCoverageTest.Endpoint;
import org.junit.jupiter.api.Test;

/**
 * {@code native/smoke-gets.txt} su sve {@code GET} putanje bez parametara putanje: {@code NativeImageSmokeIT} ih kao
 * admin sve poziva na native imageu (nikad 500 zbog refleksije). Novi GET bez popisa ruši ovaj test; ispravan popis
 * je tada u {@code target/smoke-gets.txt}.
 */
class NativeSmokeGetsTest {

    static final String RESOURCE = "/native/smoke-gets.txt";
    static final java.nio.file.Path GENERATED = java.nio.file.Path.of("target/smoke-gets.txt");

    /** Popis iz testnih resursa (i za IT), bez praznih redaka i komentara. */
    static List<String> listed() throws IOException {
        try (InputStream in = NativeSmokeGetsTest.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return List.of();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip)
                    .filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        }
    }

    static List<String> fromResources() throws Exception {
        return allGets().stream().filter(p -> !p.contains("{")).toList();
    }

    /** Sve GET putanje resursa, i s parametrima putanje ({@code /api/services/{name}}), sortirane. */
    static List<String> allGets() throws Exception {
        TreeSet<String> out = new TreeSet<>();
        for (Endpoint e : EndpointCoverageTest.endpoints()) {
            Method m = e.method();
            if (!"GET".equals(EndpointCoverageTest.httpMethod(e.type(), m))) continue;
            out.add(join(e.type().getAnnotation(Path.class), EndpointCoverageTest.find(e.type(), m, Path.class)));
        }
        return List.copyOf(out);
    }

    private static String join(Path type, Path method) {
        String p = "/" + strip(type == null ? "" : type.value());
        String sub = strip(method == null ? "" : method.value());
        if (!sub.isEmpty()) p = p.equals("/") ? "/" + sub : p + "/" + sub;
        return p;
    }

    private static String strip(String s) {
        String t = s;
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    @Test
    void listMatchesResources() throws Exception {
        List<String> expected = fromResources();
        if (expected.size() < 30) fail("premalo GET putanja: " + expected);
        if (!expected.equals(listed())) {
            Files.writeString(GENERATED, String.join("\n", expected) + "\n", StandardCharsets.UTF_8);
            fail("src/test/resources" + RESOURCE + " ne odgovara resursima; ispravan popis je u "
                    + GENERATED.toAbsolutePath());
        }
    }
}
