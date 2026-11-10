package net.slavus.spaas.repo;

import java.time.Instant;
import java.util.List;

/**
 * Commit za povijest. {@code message} je bez traileru; {@code source} je gui, drift, job ili push;
 * {@code service} je servis čije su datoteke promijenjene (null ako nijedan ili više njih).
 */
public record CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths,
        CommitSource source, String service) {

    /** Servis iz putanja services/&lt;ime&gt;/...; null ako putanje dotiču nula ili više servisa. */
    public static String serviceOf(List<String> paths) {
        String found = null;
        for (String p : paths) {
            if (!p.startsWith("services/")) continue;
            int slash = p.indexOf('/', "services/".length());
            if (slash < 0) continue;
            String name = p.substring("services/".length(), slash);
            if (found == null) found = name;
            else if (!found.equals(name)) return null;
        }
        return found;
    }
}
