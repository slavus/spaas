# Domains and routes

All HTTP(S) traffic enters the cluster through Caddy on the gateway. spaas writes Caddy's configuration from git:
every exposed service gets a route, and you can add routes to things spaas does not manage.

## A service's domain

The domain is set when you create a service and changed later in the service's **Settings** tab.

- A name without a dot, like `shop`, becomes `shop.<base domain>`. It is covered by the wildcard certificate Caddy
  gets through your DNS provider.
- With **own domain** turned on you enter any host name, like `shop.example.org`. It gets its own block in the
  Caddyfile and its own certificate (HTTP-01 or TLS-ALPN), so its DNS record must point to the gateway before you save.
- An empty field means a service without a domain: no Caddy route, reachable only inside its own network.

Next to the domain you choose the **Exposed container** and its port, which is where Caddy sends the traffic.
**Save, commit and apply** writes the domain to `app.yml`, regenerates the Caddyfile and reloads Caddy in one commit.
Changing the domain asks for confirmation first, because the old address stops working as soon as the change is
applied.

## Traffic

**Traffic** shows what Caddy on the gateway sees: requests per second and the share of 5xx responses over 24 hours, and a
table of every route with its domain, service or container, upstream, p95 latency and a 60 minute sparkline.

![The traffic page for Caddy on the gateway, with requests per second, the 5xx rate and a table of routes.](screen:routes)

Each row also shows how many days the certificate has left. The controller checks certificates every hour, and one
that is close to expiry appears under **needs attention** on the overview.

## External routes

**Routes** is for traffic to servers spaas does not manage: an old VPS, a NAS at home, a device in the office.

**New route** asks for a **Name**, a **Domain** and an **Upstream** (`http(s)://host:port`, without a path). Access is
**direct** or **through WireGuard**. Optional settings:

- **Allow private network (LAN reachable from the gateway)**. Metadata addresses, loopback, the WireGuard subnet, the
  gateway's Docker networks and the controller are never allowed.
- **Do not verify the upstream TLS certificate**, for your own device with a self-signed certificate. Prefer
  WireGuard in that case.
- **Headers to the upstream**, one `Name: value` per line.
- **Basic auth**: Caddy hashes the password with bcrypt and only the hash goes into git.

**Check reachability** opens a connection from the gateway to the upstream and reports the HTTP status or what went
wrong.

## WireGuard peers

A device behind NAT can reach the gateway over WireGuard without being a node. **New peer** asks for a name and,
optionally, the subnets behind the device. **Generate in the browser** creates the key pair in your browser; the
private key never goes to the controller. The finished `wg0.conf` is shown once: **Download wg0.conf** or **Copy** it
right then. A route **through WireGuard** then uses the peer as its upstream.

## L4 routes (TCP/UDP)

For traffic that is not HTTP (LDAPS, SSH for Git, databases, MQTT), Caddy can forward a port on the gateway. A service's
own L4 routes are in its **Settings** tab under **L4 routes (TCP/UDP)**; routes to outside servers are on the
**Routes** page. TLS can be **no TLS (plain TCP/UDP)**, terminated by Caddy, or passed through by SNI.

Adding or removing an L4 port recreates the Caddy container, so all HTTP traffic stops for a few seconds. spaas asks
before it does that. Ports 22, 80, 443, 2019, 51820 and the gateway's SSH port are reserved.

## The Caddyfile by hand

Settings → **Caddy** shows the whole Caddyfile. The **Generated part (read only)** comes from services and routes. The
**Manual part of the Caddyfile** is everything below the `# --- ručno ---` marker, and spaas never touches it. Caddy
validates every change before it is applied.

A simple manual block (one domain, one `reverse_proxy`) can be turned into something spaas manages: **Convert to a
route** makes it an external route, **Bind to a service** gives its domain to a service. The block disappears from the
manual part in the same commit.

If someone edits the Caddyfile on the gateway directly, spaas reports it as drift, the same way as a service. See
[Services](services.md#drift).
