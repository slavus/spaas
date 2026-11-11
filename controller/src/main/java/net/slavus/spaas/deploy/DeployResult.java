package net.slavus.spaas.deploy;

import java.util.Map;

/**
 * Ishod primjene na nodeu: {@code log} je čitljiv zapis naredbi i izlaza. {@code error} je uz {@code ok} prazan ili
 * napomena o dijelu koji nije primijenjen (npr. {@code CaddyApplier#IMAGE_OUTDATED}: L4 čeka nadogradnju Caddyja).
 * {@code applied}: samo uz uspješnu primjenu Caddyja, sha256 stvarno zapisanih bajtova po putanji ispod direktorija
 * Caddyja ({@code Caddyfile}, {@code conf/<rel>}); inače null.
 */
public record DeployResult(boolean ok, String log, String error, Map<String, String> applied) {

    public DeployResult(boolean ok, String log, String error) {
        this(ok, log, error, null);
    }

    public DeployResult {
        applied = applied == null ? null : Map.copyOf(applied);
    }
}
