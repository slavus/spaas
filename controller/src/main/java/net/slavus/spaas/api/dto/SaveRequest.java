package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * {@code env[].value == null} zadržava staru vrijednost (tajne); {@code env == null} zadržava cijeli stari .env.
 * {@code create == true} (čarobnjak novog servisa) odbija spremanje ako servis već postoji.
 */
public record SaveRequest(
        ServiceSpec spec, String compose, List<EnvEntry> env, String message, boolean apply, String expectedHead,
        boolean create) {}
