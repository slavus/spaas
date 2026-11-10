package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Zahtjev za spremanje servisa. {@code env} je cijeli novi .env popis; unos s {@code value == null} znači "bez
 * promjene" i zadržava staru vrijednost (za tajne koje GUI ne prikazuje). {@code env == null} zadržava cijeli
 * stari .env. {@code create == true} znači novi servis: odbija se ako servis već postoji u repou.
 *
 * <p>{@code publishWithoutDomain} je samo interni kanal (API ga ne postavlja; {@code ServiceResource} gradi zahtjev
 * bez njega): novi servis bez domene na ne-edge nodeu ipak dobiva {@code hostPort} iz {@code HostPorts} pod
 * RepoLockom i objavu izloženog kontejnera na wg IP-u (kopija vraćanja backupa). {@code hostPort} iz {@code spec} se
 * nikad ne uzima.
 *
 * <p>{@code envFooter} su komentari iza zadnje varijable; vrijedi samo uz {@code env != null} (null: bez njih).
 * {@code trailers} su dodatni traileri commita (npr. {@code Spaas-Backup} sigurnosne snimke povratka), samo interno.
 */
public record ChangeRequest(
        String service,
        byte[] compose,
        ServiceSpec spec,
        List<EnvEntry> env,
        String message,
        boolean apply,
        String expectedHead,
        String author,
        boolean create,
        boolean publishWithoutDomain,
        String envFooter,
        java.util.Map<String, String> trailers) {

    public ChangeRequest {
        trailers = trailers == null ? java.util.Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(trailers));
    }

    public ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean apply, String expectedHead, String author, boolean create, boolean publishWithoutDomain,
            String envFooter) {
        this(service, compose, spec, env, message, apply, expectedHead, author, create, publishWithoutDomain,
                envFooter, java.util.Map.of());
    }

    public ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean apply, String expectedHead, String author, boolean create, boolean publishWithoutDomain) {
        this(service, compose, spec, env, message, apply, expectedHead, author, create, publishWithoutDomain, null);
    }

    public ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean apply, String expectedHead, String author, boolean create) {
        this(service, compose, spec, env, message, apply, expectedHead, author, create, false);
    }

    /** Izmjena postojećeg ili novog servisa bez provjere postojanja. */
    public ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean apply, String expectedHead, String author) {
        this(service, compose, spec, env, message, apply, expectedHead, author, false);
    }
}
