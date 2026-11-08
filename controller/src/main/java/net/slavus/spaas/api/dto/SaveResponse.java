package net.slavus.spaas.api.dto;

public record SaveResponse(String commit, boolean applied, String applyError) {}
