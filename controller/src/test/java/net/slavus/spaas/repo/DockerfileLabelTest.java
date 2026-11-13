package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Image kontrolera nosi labelu {@code net.slavus.spaas.repo-format} s formatom repoa koji podržava: po njoj nadogradnja
 * spaasa (Task 12) prije zamjene imagea zna smije li natrag na stariji image.
 */
class DockerfileLabelTest {

    static final Path DOCKERFILE = Path.of("src/main/docker/Dockerfile.native");

    @Test
    void repoFormatArgEqualsCurrent() throws Exception {
        List<String> lines = Files.readAllLines(DOCKERFILE);
        // ARG u završnoj fazi (iza zadnjeg FROM), inače labela ne vidi vrijednost
        int lastFrom = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("FROM ")) lastFrom = i;
        }
        String finalStage = String.join("\n", lines.subList(lastFrom, lines.size()));
        Matcher arg = Pattern.compile("(?m)^ARG REPO_FORMAT=(\\d+)$").matcher(finalStage);
        assertTrue(arg.find(), "ARG REPO_FORMAT u završnoj fazi Dockerfile.native");
        assertEquals(RepoFormat.CURRENT, Integer.parseInt(arg.group(1)));
        assertTrue(Pattern.compile("net\\.slavus\\.spaas\\.repo-format=\"\\$\\{REPO_FORMAT}\"").matcher(finalStage)
                .find(), "labela net.slavus.spaas.repo-format iz ARG-a");
    }
}
