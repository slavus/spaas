# spaas/caddy: Caddy with DNS plugins (Hetzner, Cloudflare, Route 53; wildcard certificates through DNS-01) and the L4 module (TCP/UDP routes).
# The image tag is SpaasImages.CADDY; every change in this directory needs a new tag (SpaasImagesTest).
#
# DNS plugin, checked 2026-11-08:
#   https://github.com/caddy-dns/hetzner (README, go.mod; tag v2.0.1)
#   module: dns.providers.hetzner, Caddyfile: `dns hetzner {env.DNS_API_TOKEN}`
#   v2 uses libdns/hetzner v2 over the Hetzner Cloud API (hcloud-go), because Hetzner is moving DNS from the
#   old DNS Console to Cloud. The token is therefore a project Cloud API token (Read & Write), not the old DNS token.
#   The plugin needs Caddy >= 2.11.2.
#
# L4 module, checked 2026-12-28:
#   https://github.com/mholt/caddy-l4 (tag v0.1.3 of 2026-11-12; go.mod needs caddy v2.11.7, so it is built on
#   2.11.9). Modules layer4, layer4.handlers.{proxy,tls}, layer4.matchers.tls; Caddyfile: global
#   option `layer4 { tcp/:636 { @m tls sni a.b.hr  route @m { tls  proxy tcp/10.0.0.5:389 } } udp/:53 { ... } }`
#   (docs/servers.md, docs/matchers/tls.md, docs/examples/dns-over-tls.md).
#
# DNS plugins cloudflare and route53 (plan 9, spaas/caddy:0.6.0), checked 2026-11-13:
#   https://github.com/caddy-dns/cloudflare (README, go.mod; tag v0.2.4, needs caddy >= v2.7.5)
#     module: dns.providers.cloudflare, Caddyfile: `dns cloudflare {env.DNS_API_TOKEN}` ("Single-key approach";
#     API token with Zone.Zone:Read and Zone.DNS:Edit)
#   https://github.com/caddy-dns/route53 (README, go.mod; tag v1.6.3, needs caddy >= v2.10.2, go 1.25)
#     module: dns.providers.route53, Caddyfile: `dns route53 { access_key_id {env.AWS_ACCESS_KEY_ID}
#     secret_access_key {env.AWS_SECRET_ACCESS_KEY} region {env.AWS_REGION} }`
#   The blocks are rendered by DnsProviders (controller); the values are only in the .env of Caddy on the gateway.
#
# Caddy and the plugins are built as published: the official builder image of the latest caddy release (2.11.9,
# checked 2026-12-28; the tag is rebuilt upstream for Go and alpine fixes) and the latest release of each plugin, with
# the module versions they require, without `--replace` overrides. CVEs in the Go runtime or Go modules of the binary
# are taken with the next caddy (or plugin) release; Trivy reports them in code scanning but they do not fail the
# release (docs/guide/release.md, Vulnerability scans).
FROM caddy:2.11.9-builder AS builder

RUN xcaddy build \
    --with github.com/caddy-dns/hetzner/v2@v2.0.1 \
    --with github.com/caddy-dns/cloudflare@v0.2.4 \
    --with github.com/caddy-dns/route53@v1.6.3 \
    --with github.com/mholt/caddy-l4@v0.1.3

# Final stage from plain alpine, not caddy:2.11.9: the official image already carries the stock 51 MB caddy binary in
# its layers, so overwriting it shipped two binaries (124 MB image; now 68 MB, image study 2026-11-15). Below is what
# the official image sets up (caddy-docker 2.11 alpine Dockerfile) minus the sample Caddyfile/index.html (the gateway
# mounts its own conf/ on /etc/caddy). The builder already sets cap_net_bind_service (XCADDY_SETCAP=1) and COPY keeps
# it; xcaddy's default go build flags already strip the binary (-s -w), keep them.
# alpine 3.25.1, the latest alpine release (checked 2026-12-28). The caddy binary is static (CGO off), so the final
# stage does not have to match the builder's alpine release.
FROM alpine:3.25.1

# apk upgrade: OS package fixes published after the alpine image was built (the release scan fails on them)
RUN apk add --no-cache ca-certificates libcap mailcap \
    && apk upgrade --no-cache \
    && mkdir -p /config/caddy /data/caddy /etc/caddy /usr/share/caddy \
    && chmod 1777 /config/caddy /data/caddy

COPY --from=builder /usr/bin/caddy /usr/bin/caddy

ENV XDG_CONFIG_HOME=/config XDG_DATA_HOME=/data
EXPOSE 80 443 443/udp 2019
WORKDIR /srv

# Healthy when the admin API answers (`admin localhost:2019` from CaddyfileRenderer listens on 127.0.0.1; busybox wget
# goes to ::1 for "localhost"); `docker compose up --wait` waits for it when a change of L4 ports recreates the
# container (CaddyApplier).
HEALTHCHECK --interval=5s --timeout=3s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:2019/config/ || exit 1

CMD ["caddy", "run", "--config", "/etc/caddy/Caddyfile", "--adapter", "caddyfile"]
