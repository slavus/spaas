package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/** Za tajne je {@code env[].value} uvijek null. */
public record ServiceDetail(ServiceSpec spec, String compose, List<EnvEntry> env, String head) {}
