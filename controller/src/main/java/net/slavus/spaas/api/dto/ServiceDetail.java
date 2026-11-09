package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Za tajne je {@code env[].value} uvijek null. {@code sources} su kopije izvornih compose datoteka preuzetog
 * servisa (ključ je ime iz {@code adoption.composeFiles}); za servis bez preuzimanja je prazan.
 */
public record ServiceDetail(ServiceSpec spec, String compose, List<EnvEntry> env, String head,
        Map<String, String> sources) {}
