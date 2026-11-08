# spaas/caddy: Caddy s DNS pluginom za Hetzner (wildcard certifikat preko DNS-01).
#
# DNS plugin, provjereno 2026-11-08:
#   https://github.com/caddy-dns/hetzner (README, go.mod; tag v2.0.1)
#   modul: dns.providers.hetzner, Caddyfile: `dns hetzner {env.DNS_API_TOKEN}`
#   v2 koristi libdns/hetzner v2 nad Hetzner Cloud API-jem (hcloud-go), jer Hetzner seli DNS iz
#   starog DNS Consolea u Cloud. Token je zato Cloud API token projekta (Read & Write), ne stari DNS token.
#   Plugin traži Caddy >= 2.11.2.
FROM caddy:2.11.9-builder AS builder

RUN xcaddy build \
    --with github.com/caddy-dns/hetzner/v2@v2.0.1

FROM caddy:2.11.9

COPY --from=builder /usr/bin/caddy /usr/bin/caddy
