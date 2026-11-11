package net.slavus.spaas.upgrade;

import java.util.regex.Pattern;

/**
 * Reference imagea iz composea ({@code [registry/]repository[:tag][@digest]}).
 * {@code name} je izvorni zapis bez taga i digesta, da {@link #withTag} ne mijenja
 * način na koji je image napisan ({@code postgres} ostaje {@code postgres}).
 */
public record ImageRef(String registry, String repository, String tag, String digest, String name) {

    public static final String DOCKER_HUB = "docker.io";

    private static final int MAX_LEN = 512;
    private static final Pattern COMPONENT = Pattern.compile("[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]+(?::[0-9]{1,5})?");
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");

    public static ImageRef parse(String image) {
        if (image == null || image.isBlank() || image.length() > MAX_LEN) {
            throw new IllegalArgumentException("neispravan image: " + image);
        }
        String rest = image.trim();
        String digest = null;
        int at = rest.indexOf('@');
        if (at >= 0) {
            digest = rest.substring(at + 1);
            rest = rest.substring(0, at);
            if (!DIGEST.matcher(digest).matches()) {
                throw new IllegalArgumentException("neispravan digest u imageu: " + image);
            }
        }
        String tag = null;
        int slash = rest.lastIndexOf('/');
        int colon = rest.lastIndexOf(':');
        if (colon > slash) {
            tag = rest.substring(colon + 1);
            rest = rest.substring(0, colon);
            if (!TAG.matcher(tag).matches()) {
                throw new IllegalArgumentException("neispravan tag u imageu: " + image);
            }
        }
        if (tag == null && digest == null) tag = "latest";
        String name = rest;
        String registry = DOCKER_HUB;
        String repository = rest;
        int first = rest.indexOf('/');
        if (first > 0) {
            String head = rest.substring(0, first);
            if (head.contains(".") || head.contains(":") || head.equals("localhost")) {
                if (!HOST.matcher(head).matches()) {
                    throw new IllegalArgumentException("neispravan registry u imageu: " + image);
                }
                registry = head;
                repository = rest.substring(first + 1);
            }
        }
        if (registry.equals("index.docker.io")) registry = DOCKER_HUB;
        for (String part : repository.split("/", -1)) {
            if (!COMPONENT.matcher(part).matches()) {
                throw new IllegalArgumentException("neispravan naziv imagea: " + image);
            }
        }
        if (registry.equals(DOCKER_HUB) && !repository.contains("/")) {
            repository = "library/" + repository;
        }
        return new ImageRef(registry, repository, tag, digest, name);
    }

    /** Host za Registry HTTP API v2. */
    public String apiHost() {
        return registry.equals(DOCKER_HUB) ? "registry-1.docker.io" : registry;
    }

    /** Ključ predmemorije tagova: {@code registry/repository}. */
    public String cacheKey() {
        return registry + "/" + repository;
    }

    /** Isti image s drugim tagom (digest se izbacuje), u izvornom zapisu. */
    public String withTag(String newTag) {
        if (newTag == null || !TAG.matcher(newTag).matches()) {
            throw new IllegalArgumentException("neispravan tag: " + newTag);
        }
        return name + ":" + newTag;
    }
}
