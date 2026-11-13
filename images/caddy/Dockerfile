# spaas/caddy: Caddy s DNS pluginovima (Hetzner, Cloudflare, Route 53; wildcard certifikat preko DNS-01) i L4 modulom (TCP/UDP rute).
# Tag imagea je SpaasImages.CADDY; svaka izmjena ovog direktorija traži novi tag (SpaasImagesTest).
#
# DNS plugin, provjereno 2026-11-08:
#   https://github.com/caddy-dns/hetzner (README, go.mod; tag v2.0.1)
#   modul: dns.providers.hetzner, Caddyfile: `dns hetzner {env.DNS_API_TOKEN}`
#   v2 koristi libdns/hetzner v2 nad Hetzner Cloud API-jem (hcloud-go), jer Hetzner seli DNS iz
#   starog DNS Consolea u Cloud. Token je zato Cloud API token projekta (Read & Write), ne stari DNS token.
#   Plugin traži Caddy >= 2.11.2.
#
# L4 modul, provjereno 2026-11-10:
#   https://github.com/mholt/caddy-l4 (tag v0.1.2 od 2026-07-16, commit 42db5690; go.mod traži caddy v2.11.4,
#   pa se gradi nad 2.11.9). Moduli layer4, layer4.handlers.{proxy,tls}, layer4.matchers.tls; Caddyfile: globalna
#   opcija `layer4 { tcp/:636 { @m tls sni a.b.hr  route @m { tls  proxy tcp/10.0.0.5:389 } } udp/:53 { ... } }`
#   (docs/servers.md, docs/matchers/tls.md, docs/examples/dns-over-tls.md).
#
# DNS pluginovi cloudflare i route53 (plan 9, spaas/caddy:0.6.0), provjereno 2026-11-13:
#   https://github.com/caddy-dns/cloudflare (README, go.mod; tag v0.2.4, traži caddy >= v2.7.5)
#     modul: dns.providers.cloudflare, Caddyfile: `dns cloudflare {env.DNS_API_TOKEN}` („Single-key approach“;
#     API token s pravima Zone.Zone:Read i Zone.DNS:Edit)
#   https://github.com/caddy-dns/route53 (README, go.mod; tag v1.6.3, traži caddy >= v2.10.2, go 1.25)
#     modul: dns.providers.route53, Caddyfile: `dns route53 { access_key_id {env.AWS_ACCESS_KEY_ID}
#     secret_access_key {env.AWS_SECRET_ACCESS_KEY} region {env.AWS_REGION} }`
#   Blokove iscrtava DnsProviders (kontroler); vrijednosti su samo u .env Caddyja na edgeu.
FROM caddy:2.11.9-builder AS builder

RUN xcaddy build \
    --with github.com/caddy-dns/hetzner/v2@v2.0.1 \
    --with github.com/caddy-dns/cloudflare@v0.2.4 \
    --with github.com/caddy-dns/route53@v1.6.3 \
    --with github.com/mholt/caddy-l4@v0.1.2

FROM caddy:2.11.9

COPY --from=builder /usr/bin/caddy /usr/bin/caddy

# Zdrav kad odgovara admin API (`admin localhost:2019` iz CaddyfileRenderer sluša na 127.0.0.1; busybox wget za
# "localhost" ide na ::1); `docker compose up --wait` na njega čeka kad promjena L4 portova rekreira kontejner
# (CaddyApplier).
HEALTHCHECK --interval=5s --timeout=3s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:2019/config/ || exit 1
