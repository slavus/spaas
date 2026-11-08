package net.slavus.spaas.change;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.repo.GitStore;

/** Primatelji za šifriranje tajni, iz {@code cluster/recipients.txt} u repou. */
public final class Recipients {

    public static final String PATH = "cluster/recipients.txt";

    private Recipients() {}

    public static List<String> read(GitStore git) {
        byte[] bytes = git.read(PATH).orElseThrow(() -> new IllegalStateException("U repou nedostaje " + PATH));
        List<String> out = new String(bytes, StandardCharsets.UTF_8).lines()
                .map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .toList();
        if (out.isEmpty()) {
            throw new IllegalStateException("U " + PATH + " nema nijednog primatelja");
        }
        return out;
    }
}
