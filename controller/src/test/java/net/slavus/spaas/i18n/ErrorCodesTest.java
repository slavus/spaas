package net.slavus.spaas.i18n;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Kodovi grešaka koje poslužitelj vraća ({@code code} u tijelu odgovora, kršenju, upozorenju ili poslu) popisani su u
 * {@code webui/src/lib/i18n/error-codes.txt}, a GUI za svaki ima prijevod {@code greska.kod.<CODE>} (vitest
 * {@code errorCodes.test.ts}). Novi kod bez popisa ruši ovaj test; ispravan popis je tada u
 * {@code target/error-codes.txt}.
 */
class ErrorCodesTest {

    static final Path SOURCES = Path.of("src/main/java/net/slavus/spaas");
    static final Path LIST = Path.of("src/main/webui/src/lib/i18n/error-codes.txt");
    static final Path GENERATED = Path.of("target/error-codes.txt");

    private static final String CODE = "\"([A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*)\"";

    /** Mjesta na kojima nastaje kod greške. */
    static final List<Pattern> PATTERNS = List.of(
            // kršenja, upozorenja i iznimke s kodom: new Violation("X", …), invalid("X", …), new Warning("X", …),
            // nalazi provjere prije prebacivanja mreže: new Problem("X", …), zapreke vlastitog Caddyja: new Blocker("X", …)
            Pattern.compile("\\b(?:[Vv]iolation|invalid|SubnetProblem|Problem|CatalogConflictException|Warning|Blocker)\\(\\s*"
                    + CODE),
            // pomoćne metode resursa: error(status, "X", poruka)
            Pattern.compile("\\berror\\([^;\"]*?,\\s*" + CODE),
            Pattern.compile("\\brequireName\\(\\w+,\\s*" + CODE),
            // tijelo odgovora: Map.of("code", "X", …)
            Pattern.compile("\"code\",\\s*" + CODE),
            // konstante: CODE = "X", ForbiddenException.FORBIDDEN, NodeService.NOT_ACCEPTABLE…
            Pattern.compile("static final String \\w+\\s*=\\s*" + CODE + ";"));

    /** Konstante istog oblika koje nisu kodovi grešaka nego imena ključeva tajni. */
    static final Set<String> NOT_CODES = Set.of("BIND_PASSWORD", "SMTP_PASSWORD", "WEBHOOK_SECRET", "WEBHOOK_URL",
            "USERNAME", "PASSWORD", "TLS_P12_PASSWORD");

    static TreeSet<String> fromSources() throws IOException {
        TreeSet<String> codes = new TreeSet<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                for (Pattern p : PATTERNS) {
                    Matcher m = p.matcher(text);
                    while (m.find()) {
                        if (!NOT_CODES.contains(m.group(1))) codes.add(m.group(1));
                    }
                }
            }
        }
        return codes;
    }

    static List<String> committed() throws IOException {
        if (!Files.exists(LIST)) return List.of();
        return Files.readAllLines(LIST, StandardCharsets.UTF_8).stream().map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
    }

    private static String brief(TreeSet<String> codes) {
        return codes.size() <= 10 ? codes.toString() : codes.stream().limit(10).toList() + " i još " + (codes.size() - 10);
    }

    @Test
    void committedListMatchesSources() throws IOException {
        TreeSet<String> expected = fromSources();
        assertTrue(expected.size() > 100, "premalo kodova: " + expected.size());
        List<String> actual = committed();
        if (!List.copyOf(expected).equals(actual)) {
            Files.createDirectories(GENERATED.getParent());
            Files.writeString(GENERATED, String.join("\n", expected) + "\n", StandardCharsets.UTF_8);
            TreeSet<String> missing = new TreeSet<>(expected);
            missing.removeAll(actual);
            TreeSet<String> extra = new TreeSet<>(actual);
            extra.removeAll(expected);
            fail(LIST + " ne odgovara izvorima (nedostaje " + brief(missing) + ", višak " + brief(extra)
                    + "; abecedni redoslijed); "
                    + "ispravan popis je u " + GENERATED.toAbsolutePath()
                    + " — kopiraj ga i dodaj greska.kod.<CODE> u katalog GUI-ja");
        }
    }
}
