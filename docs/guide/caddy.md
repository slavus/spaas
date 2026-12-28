# Customizing Caddy

Caddy on the gateway serves every domain of the cluster. spaas writes most of its configuration from git, and leaves
a manual part where you can add whatever Caddy supports. This guide covers what spaas generates, how to extend it, and
which kind of route fits which special case.

The Caddyfile is `caddy/Caddyfile` in the cluster repository and `<base path>/caddy/conf/Caddyfile` on the gateway
(by default `/apps/caddy`; `/apps/spaas-caddy` when a takeover found `/apps/caddy` in use). Settings
→ **Caddy** shows both parts and the history of changes.

## What spaas generates

Everything above the line `# --- ručno ---` is generated from `cluster.yml`, the services' `app.yml` and the
external routes. Do not edit it: the next change of any service or route writes it again. It contains, in order:

- Global options: the ACME email, the admin API on `localhost:2019` (inside the Caddy container only), request
  metrics per host, a 10 second limit for reading request headers, and the `layer4` listeners for
  [L4 routes](#l4-routes).
- The wildcard site `*.<base domain>`, with the wildcard certificate from your DNS provider (or `tls internal`
  with the internal CA). Inside it:
  - `spaas.<base domain>` goes to the controller. Webhook requests are limited to 1 MiB, and the client address is
    passed to the controller with a secret header, so the controller can trust it for login throttling and the audit
    log;
  - one `handle` per service, matched by host, with a `reverse_proxy` to the service's container;
  - one `handle` per external route, with the matcher name `route_<name>`;
  - a final `handle { abort }`: a host nobody claims gets no response, not someone else's site.
- One site block per own domain (a service or route on a domain outside `*.<base domain>`, or more than one label
  below it). Caddy gets a certificate for each with HTTP-01 or TLS-ALPN, so its DNS record must point to the gateway.

A service's upstream depends on where it runs: on the gateway it is the container name over the Docker network
`spaas-network` (`<service>-<container>-1:<port>`); on a worker it is the worker's WireGuard address and the host port
spaas assigned (`<wg IP>:<host port>`). See [Network](network.md).

External routes add a few directives from the **Routes** page: `basic_auth` with a bcrypt hash, `header_up` for the
**Headers to the upstream**, and `tls_insecure_skip_verify` when **Do not verify the upstream TLS certificate** is
on. An upstream given by host name is resolved when you save the route and pinned to that address, with the name kept
in the `Host` header and in the TLS server name. See [Domains and routes](domains-routes.md#external-routes).

## The manual part

Everything below `# --- ručno ---` is yours. spaas copies it byte for byte into every new Caddyfile and never
changes it. In Settings → **Caddy**, **Manual part of the Caddyfile** lists it block by block: **Edit** one block, or
**Edit the whole manual part**. **Save and apply** commits the change and reloads Caddy.

![The traffic page for Caddy on the gateway, with requests per second, the 5xx rate and a table of routes.](screen:routes)

Before anything is committed, spaas checks the new text:

- No global options block. Caddy allows only one, and spaas writes it at the top. Global settings you need (for
  example a different `servers` option) are not possible in the manual part.
- No domain that spaas already uses: `spaas.<base domain>`, a service's domain or an external route's domain. A
  second site block for the same host would collide with the generated one.
- No secrets in plain text. Arguments of `dns`, `token`, `password`, `secret`, `key` and similar directives must be
  placeholders such as `{env.NAME}`. Put the value in `/apps/caddy/.env` on the gateway (mode 0600, never in git) and
  recreate Caddy so it sees the new variable: `docker compose up -d --force-recreate` in `/apps/caddy`.
- Caddy validates it. spaas runs `caddy validate` on the gateway over the whole new Caddyfile. An error comes back
  with Caddy's message and line number, and nothing is committed. If Caddy is not running, the change cannot be
  checked and is refused too.

Files under `caddy/conf/` in git are written next to the Caddyfile on the gateway, so the manual part can `import`
them. The page lists them under **Files the Caddyfile imports (caddy/conf/)** and lets you edit existing ones with the
same checks; add new ones with a push to the repository. A file that contains a private key is refused: keys do not
belong in git.

Two typical manual blocks, a redirect from an old domain and a second domain with its own response header:

```text title="Caddyfile (manual part)"
old.example.org {
	redir https://shop.example.com{uri} permanent
}

status.example.org {
	header Strict-Transport-Security "max-age=31536000"
	reverse_proxy 10.10.0.3:18002
}
```

### From manual to managed

A simple block (one domain, one `reverse_proxy`, optionally `encode` and `header`) can be handed over to spaas:

- **Convert to a route** turns it into an external route on the **Routes** page;
- **Bind to a service** gives its domain to a service whose exposed container is exactly the block's upstream and
  which has no domain yet.

The block disappears from the manual part in the same commit. `encode` and `header` lines are not generated by spaas
and are lost; the dialog lists them and asks you to confirm. More complex blocks (several addresses, other
directives, a port in the address) stay manual.

### Edits on the gateway

If someone edits the Caddyfile or a `caddy/conf/` file on the gateway directly, spaas reports it as drift. You can
accept the change into git or reset the gateway to the git version. See [Services](services.md#drift).

## Existing Caddy and custom images

On a server that already runs Caddy in a container, spaas can take it over (Nodes → gateway → discovery → **Take over
Caddy**, see [Existing server](install.md#existing-server)). What happens to your setup:

| Yours | After the takeover |
|---|---|
| Sites in the Caddyfile and the files it imports | Kept in the [manual part](#the-manual-part) and in `caddy/conf/`; files outside the configuration directory and imports with a wildcard have to be copied by hand |
| Global options | Only a comment in the Caddyfile. spaas writes its own global options block |
| Extra published ports, networks, other mounts | Kept; the mounts are read-only |
| `{env.X}` variables | Copied to the `.env` of spaas Caddy, not to git |
| Image | Replaced with `spaas-caddy`: Caddy with the Hetzner, Cloudflare and Route 53 DNS modules and the L4 module |

A custom Caddy image is not supported. If your Caddyfile needs a module that `spaas-caddy` does not have, the takeover
fails after the old Caddy is stopped: spaas starts the old Caddy again, and the sites are unavailable in between. Check
the modules first with `caddy list-modules --skip-standard` in your container.

Until you take it over, your Caddy keeps running untouched, but spaas does not add routes or certificates for services
to it.

## L4 routes

For traffic that is not HTTP, Caddy listens on extra ports with its `layer4` module. A service's L4 routes are in its
**Settings** tab under **L4 routes (TCP/UDP)**; routes to servers outside the cluster are on the **Routes** page.

Each L4 route has a port on the gateway, TCP or UDP, an upstream and a TLS mode:

| TLS mode | What Caddy does | Use it for |
|---|---|---|
| **no TLS (plain TCP/UDP)** | Forwards the bytes as they are | SSH for Git, MQTT, game servers, protocols that do their own TLS or STARTTLS |
| **Caddy terminates TLS (certificate for the SNI)** | Decrypts with its own certificate, forwards plain TCP | LDAPS or a database in front of a service that speaks only plain TCP |
| **passthrough by SNI (no decryption)** | Reads the SNI and forwards the encrypted stream | A service that must hold its own certificate and key |

Rules, checked when you save:

- Ports 22, 80, 443, 2019, 51820 and the gateway's SSH port are reserved, and a port used by a site in the manual
  part cannot be an L4 port.
- UDP works only without TLS.
- Terminating TLS needs an SNI that Caddy holds a certificate for: one label below the base domain (covered by the
  wildcard) or the domain of an HTTP route.
- Several routes can share one port only with TLS and different SNIs; otherwise a port has one owner.

Adding or removing an L4 port changes the ports the Caddy container publishes, so Caddy is recreated and HTTP stops
for a few seconds; spaas asks first and restores the previous state if the new Caddy does not come up within 60
seconds. Changing a route on a port that already exists is a plain reload. L4 routes need the spaas Caddy image with
the L4 module; with an older image they are saved to git but not applied until you **Upgrade Caddy**.

The manual part cannot declare its own `layer4` listeners, because they belong to the global options block.

## Choosing the right tool

| You need | Use |
|---|---|
| A service on a domain, HTTPS | The service's domain in **Settings**. Caddy terminates TLS and talks plain HTTP to the container |
| A server or device outside the cluster on a domain | An external route on the **Routes** page |
| Basic auth or extra request headers in front of an outside server | An external route with **Basic auth** or **Headers to the upstream** |
| Response headers, redirects, static files, rewrites | A block in the manual part, on a domain no service or route uses |
| Non-HTTP traffic | An L4 route |
| A service that must present its own certificate (LDAPS, mail, a database with TLS) | [TLS certificate delivery](tls-delivery.md): Caddy obtains the certificate and spaas copies it to the service |
| A service that obtains its own certificate | An L4 route with passthrough by SNI; the service then gets and renews the certificate itself |

Caddy terminating TLS and certificate delivery are different things. When Caddy terminates TLS (an HTTPS domain, or
an L4 route that terminates TLS), the certificate never leaves the gateway and the container speaks plain traffic.
With certificate delivery the container terminates TLS itself, with the certificate Caddy obtained for its name;
see [TLS certificate delivery](tls-delivery.md).

spaas does not add directives to a service's generated route. If a service needs special handling (response headers,
redirects, path rules), the simplest choices are to do it in the application, or to serve it on a second domain from
a manual block that proxies to the same upstream the generated route uses (shown on the **Traffic** page). A manual
block does not follow the service when it moves to another server, so update its upstream after a move.
