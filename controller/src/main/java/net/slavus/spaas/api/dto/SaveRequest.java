package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * {@code env[].value == null} zadržava staru vrijednost (tajne); {@code env == null} zadržava cijeli stari .env.
 * {@code create == true} se odbija s 422 {@code USE_POST_SERVICES}: novi servis se stvara kroz
 * {@code POST /api/services}. {@code env[].secret} je
 * ručna oznaka tajne, {@code env[].comment} komentari prije varijable, {@code envFooter} komentari na kraju; maskirani
 * komentari ({@code #KLJUČ=••••}) vraćaju se u izvorni oblik.
 */
public record SaveRequest(
        ServiceSpec spec, String compose, List<EnvEntry> env, String message, boolean apply, String expectedHead,
        boolean create, String envFooter) {}
