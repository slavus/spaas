package net.slavus.spaas.adopt;

import java.util.List;

/**
 * Kontejner na nodeu. {@code ports} su u obliku {@code 0.0.0.0:8080->80/tcp}, {@code mounts} u obliku
 * {@code volume:<ime>:<odredište>} ili {@code bind:<izvor>:<odredište>}.
 */
public record ContainerInfo(
        String id,
        String name,
        String service,
        String image,
        String state,
        List<String> ports,
        List<String> mounts,
        List<String> networks) {}
