package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Zahtjev za spremanje servisa. {@code env} je cijeli novi .env popis; unos s {@code value == null} znači "bez
 * promjene" i zadržava staru vrijednost (za tajne koje GUI ne prikazuje). {@code env == null} zadržava cijeli
 * stari .env. {@code create == true} znači novi servis: odbija se ako servis već postoji u repou.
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
        boolean create) {

    /** Izmjena postojećeg ili novog servisa bez provjere postojanja. */
    public ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean apply, String expectedHead, String author) {
        this(service, compose, spec, env, message, apply, expectedHead, author, false);
    }
}
