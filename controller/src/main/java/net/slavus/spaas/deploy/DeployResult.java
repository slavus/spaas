package net.slavus.spaas.deploy;

/**
 * Ishod primjene na nodeu: {@code log} je čitljiv zapis naredbi i izlaza. {@code error} je uz {@code ok} prazan ili
 * napomena o dijelu koji nije primijenjen (npr. {@code CaddyApplier#IMAGE_OUTDATED}: L4 čeka nadogradnju Caddyja).
 */
public record DeployResult(boolean ok, String log, String error) {}
