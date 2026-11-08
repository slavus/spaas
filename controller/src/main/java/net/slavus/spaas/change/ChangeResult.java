package net.slavus.spaas.change;

/** Ishod spremanja: commit je uvijek pushan; {@code applyError} je null kad primjena nije tražena ili je uspjela. */
public record ChangeResult(String commit, boolean applied, String applyError) {}
