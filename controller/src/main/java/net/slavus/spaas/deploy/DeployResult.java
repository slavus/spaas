package net.slavus.spaas.deploy;

/** Ishod primjene na nodeu: {@code log} je čitljiv zapis naredbi i izlaza, {@code error} je prazan kad je {@code ok}. */
public record DeployResult(boolean ok, String log, String error) {}
