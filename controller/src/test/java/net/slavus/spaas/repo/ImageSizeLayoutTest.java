package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Image size decisions from the image study (.superpowers/image-study.md): Caddy's final stage is plain alpine (the
 * official caddy image would ship its stock binary under ours), the native build uses {@code -Os} and the JVM image
 * runs on a jlink runtime on alpine instead of the 457 MB UBI OpenJDK base.
 */
class ImageSizeLayoutTest {

    static final Path REPO = Path.of("..");

    /** Lines of the last stage (after the last FROM). */
    static String finalStage(Path dockerfile) throws Exception {
        List<String> lines = Files.readAllLines(dockerfile);
        int lastFrom = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("FROM ")) lastFrom = i;
        }
        return String.join("\n", lines.subList(lastFrom, lines.size()));
    }

    @Test
    void caddyFinalStageIsAlpineWithBuiltBinary() throws Exception {
        String stage = finalStage(REPO.resolve("images/caddy/Dockerfile"));
        assertTrue(Pattern.compile("^FROM alpine:[0-9.]+@sha256:[0-9a-f]{64}\\n").matcher(stage).find(), stage);
        assertTrue(stage.contains("COPY --from=builder /usr/bin/caddy /usr/bin/caddy"), stage);
        assertTrue(stage.contains("HEALTHCHECK"), stage);
        String df = Files.readString(REPO.resolve("images/caddy/Dockerfile"));
        assertFalse(df.contains("XCADDY_GO_BUILD_FLAGS"), "keep xcaddy default flags (strip -s -w)");
    }

    @Test
    void nativeBuildOptimizesForSize() throws Exception {
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        assertTrue(Pattern.compile("(?m)^quarkus\\.native\\.additional-build-args=(.*\\\\\\n)*\\s*-Os\\s*$")
                .matcher(props).find(), "-Os in quarkus.native.additional-build-args");
    }

    @Test
    void jvmImageRunsOnJlinkRuntimeOnAlpine() throws Exception {
        Path dockerfile = Path.of("src/main/docker/Dockerfile.jvm");
        String df = Files.readString(dockerfile);
        assertTrue(Pattern.compile("(?m)^FROM eclipse-temurin:25[^ ]*-jdk-alpine[^ ]* AS jlink$").matcher(df).find(),
                "jlink stage from a temurin JDK on alpine");
        assertTrue(Pattern.compile("(?m)^\\s*jlink ").matcher(df).find() || df.contains("RUN jlink"), "jlink call");
        String stage = finalStage(dockerfile);
        assertTrue(Pattern.compile("^FROM alpine:[0-9.]+@sha256:[0-9a-f]{64}\\n").matcher(stage).find(), stage);
        assertTrue(stage.contains("COPY --from=jlink /jre /opt/java"), stage);
        assertFalse(df.contains("ubi9/openjdk"), "no UBI OpenJDK base");
        // backup/ScriptSyntax runs `bash -n` in the controller process; alpine has no bash by default
        assertTrue(Pattern.compile("(?m)^RUN apk add --no-cache bash\\b").matcher(stage).find(), "bash in the JVM image");
    }

    @Test
    void sqliteWithoutHibernateDialects() throws Exception {
        String pom = Files.readString(Path.of("pom.xml"));
        assertTrue(Pattern.compile("<artifactId>quarkus-jdbc-sqlite</artifactId>[\\s\\S]*?<exclusions>[\\s\\S]*?"
                + "<artifactId>hibernate-community-dialects</artifactId>[\\s\\S]*?</exclusions>").matcher(pom).find(),
                "hibernate-community-dialects excluded (spaas uses plain JDBC, no JPA)");
    }
}
