package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.RecipientsFile;

/** Primatelji za šifriranje tajni, iz {@code cluster/recipients.txt} u repou. */
public final class Recipients {

    public static final String PATH = "cluster/recipients.txt";

    private Recipients() {}

    public static List<String> read(GitStore git) {
        byte[] bytes = git.read(PATH).orElseThrow(() -> new IllegalStateException("U repou nedostaje " + PATH));
        // oznake (# cluster, # recovery: …) su komentari; šifrira se za sve primatelje
        List<String> out = RecipientsFile.recipients(bytes);
        if (out.isEmpty()) {
            throw new IllegalStateException("U " + PATH + " nema nijednog primatelja");
        }
        return out;
    }
}
