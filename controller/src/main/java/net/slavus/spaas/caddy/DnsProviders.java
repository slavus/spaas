package net.slavus.spaas.caddy;

import java.util.List;
import java.util.Optional;

/**
 * DNS provideri za wildcard certifikat (ACME DNS-01) koje {@code spaas/caddy} zna. Vrijednosti varijabli su samo u
 * {@code .env} Caddyja na edgeu ({@code <basePath>/<dir>/.env}, 0600), nikad u gitu ni u odgovoru API-ja; Caddyfile ih
 * čita kao {@code {env.X}}.
 *
 * <p>Sintaksa {@code dns} bloka, provjereno 2026-11-13 u README-u pluginova:
 * <ul>
 *   <li>hetzner (github.com/caddy-dns/hetzner v2.0.1): {@code dns hetzner {env.DNS_API_TOKEN}}</li>
 *   <li>cloudflare (github.com/caddy-dns/cloudflare v0.2.4, „Single-key approach“): {@code dns cloudflare
 *       {env.CF_API_TOKEN}}; ovdje s varijablom {@code DNS_API_TOKEN} (API token s pravima Zone.Zone:Read i
 *       Zone.DNS:Edit)</li>
 *   <li>route53 (github.com/caddy-dns/route53 v1.6.3, „Configuration“): blok {@code dns route53 { access_key_id …
 *       secret_access_key … region … }}; {@code region} je od 1.6 neobavezan (zadano {@code $AWS_REGION} ili
 *       us-east-1)</li>
 * </ul>
 */
public final class DnsProviders {

    /**
     * {@code id} je vrijednost {@code dnsProvider} u {@code cluster.yml}, {@code caddyName} ime modula
     * ({@code dns.providers.<caddyName>}), {@code envKeys} varijable u {@code .env} Caddyja (sve obavezne), a
     * {@code since} prvi tag {@code spaas/caddy} s pluginom (null: plugin je u svakom {@code spaas/caddy}).
     */
    public record Provider(String id, String caddyName, List<String> envKeys, String since) {

        public Provider(String id, String caddyName, List<String> envKeys) {
            this(id, caddyName, envKeys, null);
        }

        /** Ima li Caddy s imageom {@code image} (iz composea na edgeu) plugin ovog providera. */
        public boolean supportedBy(String image) {
            return image != null && (since == null || CaddyCompose.imageAtLeast(image, since));
        }
    }

    /** Prvi tag {@code spaas/caddy} s pluginovima cloudflare i route53 (plan 9). */
    public static final String PLUGINS_SINCE = "0.6.0";

    public static final List<Provider> SUPPORTED = List.of(
            new Provider("hetzner", "hetzner", List.of("DNS_API_TOKEN")),
            new Provider("cloudflare", "cloudflare", List.of("DNS_API_TOKEN"), PLUGINS_SINCE),
            new Provider("route53", "route53", List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_REGION"),
                    PLUGINS_SINCE));

    private DnsProviders() {}

    public static Optional<Provider> find(String id) {
        return SUPPORTED.stream().filter(p -> p.id().equals(id)).findFirst();
    }

    /** Sve varijable svih providera (redom, bez ponavljanja): pri promjeni providera se stare brišu iz {@code .env}. */
    public static List<String> allEnvKeys() {
        return SUPPORTED.stream().flatMap(p -> p.envKeys().stream()).distinct().toList();
    }

    /**
     * {@code tls} blok wildcard stranice ({@code \t}-uvučen) za providera {@code id}. Nepoznat provider (ručno upisan
     * {@code cluster.yml}) dobiva oblik s jednim tokenom, kao prije plana 9.
     */
    public static String tlsBlock(String id, String indent) {
        String in = indent + "\t";
        if ("route53".equals(id)) {
            return indent + "tls {\n" + in + "dns route53 {\n"
                    + in + "\taccess_key_id {env.AWS_ACCESS_KEY_ID}\n"
                    + in + "\tsecret_access_key {env.AWS_SECRET_ACCESS_KEY}\n"
                    + in + "\tregion {env.AWS_REGION}\n"
                    + in + "}\n" + indent + "}\n";
        }
        String name = find(id).map(Provider::caddyName).orElse(id);
        return indent + "tls {\n" + in + "dns " + name + " {env.DNS_API_TOKEN}\n" + indent + "}\n";
    }
}
