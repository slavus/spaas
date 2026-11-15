# TLS certificate delivery

Caddy on the gateway is the only place in a cluster that obtains and renews certificates (ACME). Most services never
touch a certificate: Caddy terminates HTTPS for them, or terminates TLS on an L4 route. Some applications have to hold
the certificate themselves. For those, spaas copies the certificate Caddy obtained to the service's node, into the
service directory, and reloads or restarts the application after each renewal.

## Termination or delivery?

Prefer *termination in Caddy* whenever the application can accept plain traffic behind Caddy:

- HTTP(S) services: the normal route (`domain` in `app.yml`).
- Implicit-TLS protocols the application can also speak without TLS (LDAPS on 636 in front of plain LDAP, IMAPS on
  993 in front of plain IMAP, MQTT over TLS): an L4 route with `tls: terminate` (see
  [Domains and routes](domains-routes.md)). Nothing to deliver, nothing to reload.

Use *delivery* when the application must do TLS itself:

- STARTTLS (SMTP on 25/587, IMAP on 143, LDAP on 389): the upgrade happens inside the application protocol, Caddy
  cannot terminate it.
- `passthrough` L4 routes, clients that pin or check the certificate directly, mutual TLS in the application.
- Databases and brokers whose TLS settings you want end to end (PostgreSQL, MariaDB, MQTT brokers).

Both can be combined: a mail server gets a delivered certificate for STARTTLS on 587 and can still use it for 993.

## Labels

Delivery is requested with labels on the container in `compose.yml`:

| Label | Meaning |
|---|---|
| `spaas.tls.name` | One or more names, comma-separated. The first name names the directory. |
| `spaas.tls.dir` | Absolute path in the container where `./_data/certs/<first name>` is mounted |
| `spaas.tls.format` | `pem` (default), `combined` or `pkcs12` |
| `spaas.tls.reload` | Optional reload command as a JSON list, e.g. `["nginx", "-s", "reload"]` |
| `spaas.owner` | Optional `uid[:gid]` that owns the delivered files (the user the application runs as) |

Allowed names: the service's domain, its subdomains and the `sni` names of its own L4 routes. A wildcard
`*.<service domain>` needs a DNS provider in the cluster settings (DNS-01). Templates from a catalogue follow the same
rule, so a template cannot request a certificate for someone else's domain. Several services may request the same name
(for example SMTP and IMAP in two services); Caddy keeps it until no service needs it.

The container must mount its own directory *read-only*:

```yaml
volumes:
  - ./_data/certs/ldap.example.com:/certs:ro
```

When any container of the service has `spaas.tls.name`, no container of the service may mount `./_data`,
`./_data/certs` or anything below it other than this one read-only mount. The validator refuses the service
otherwise (`TLS_MOUNT_MISSING`, `TLS_CERTS_EXPOSED`).

## Formats

| Format | Files in the mounted directory |
|---|---|
| `pem` | `fullchain.pem` (certificate and chain, 0644) and `privkey.pem` (key, 0600) |
| `combined` | `combined.pem`: key first, then the chain (0600) |
| `pkcs12` | `cert.p12` (0600), alias = first name, password in the service secret `TLS_P12_PASSWORD` |

For `pkcs12` spaas generates `TLS_P12_PASSWORD` in the service's `.env` when the format is first requested; the
application reads it from there (`env_file: .env`). The PKCS#12 file is built by the controller (PBES2 AES-256 with
HMAC-SHA256: OpenSSL 1.1.1 or newer, Java 8u301 or newer); the password never appears on a command line.
A service pushed to the repository directly (not saved through spaas) must add `TLS_P12_PASSWORD` to its
secrets itself; without it the deploy fails at once with that hint.

## Layout on the node

```
<service>/_data/certs/<first name>/
  .live -> .gen-<hash>-<random>/      # switched with one rename
  .gen-<hash>-<random>/fullchain.pem
  .gen-<hash>-<random>/privkey.pem
  fullchain.pem -> .live/fullchain.pem
  privkey.pem -> .live/privkey.pem
```

Each version is written whole into a new `.gen-…` directory, then `.live` is switched with a single rename, so the
application always sees either the old or the new pair, never a mix. The stable names (`fullchain.pem`, …) are
relative links through `.live`; point the application at those. Older generations are deleted after the switch. The
directory itself belongs to root; only the files get the owner from `spaas.owner`. A wildcard name uses the
directory `_wildcard.<domain>`.

`_data/certs` is never in a backup. After a restore or a move the certificate is delivered again before the service
starts.

## Renewal, reload and restart

The controller checks every 10 minutes. When Caddy has renewed the certificate (its content differs from what was
delivered), spaas delivers the new pair and then:

- runs the reload command if `spaas.tls.reload` is set: `docker compose exec -T <container> <command…>`;
- otherwise restarts that container: `docker compose restart <container>`.

Nothing is reloaded or restarted when the content is the same (also not after a controller restart or a move). If
the files on the node were changed by hand, they are delivered again, without a restart when the content matches.

On the first deploy the service waits up to 10 minutes for the certificate (job step "Waiting for certificate").
Without it the job fails with the reason (DNS does not point to the gateway, DNS provider, rate limit) and the
containers that need it are not started.

![The web service page; the TLS tab is one of the tabs next to Settings.](screen:service-detail)

The service's **TLS** tab shows the names, issuer, expiry, node, last delivery and the last error; **Deliver now**
(`svc.deploy`) runs the check at once as a job. Warnings on the overview: certificate expires in less than 14 days,
delivery failed, reload or restart failed.

## Example: OpenLDAP (StartTLS and LDAPS)

```yaml
services:
  openldap:
    image: bitnami/openldap:2.6
    restart: unless-stopped
    env_file: [.env]
    networks: [internal]
    environment:
      LDAP_ENABLE_TLS: "yes"
      LDAP_TLS_CERT_FILE: /certs/fullchain.pem
      LDAP_TLS_KEY_FILE: /certs/privkey.pem
      LDAP_TLS_CA_FILE: /certs/fullchain.pem
    volumes:
      - ./_data/openldap:/bitnami/openldap
      - ./_data/certs/ldap.example.com:/certs:ro
    labels:
      spaas.backup: files
      spaas.owner: "1001"
      spaas.tls.name: ldap.example.com
      spaas.tls.dir: /certs
    deploy:
      resources:
        limits: {cpus: "1", memory: 256M}
```

slapd reads the certificate only at start, so there is no reload label: the container is restarted after a renewal.
Add L4 routes for 389 (`tls: none`, StartTLS in slapd) and 636 (`tls: passthrough`, `sni: ldap.example.com`) so the
name belongs to the service.

The `lldap` catalogue template works the same way: LDAPS on 6360 with the delivered certificate for the service
domain (`LLDAP_LDAPS_OPTIONS__*` in its `compose.yml`), restarted after a renewal. Publish it with an L4 route on 636,
`tls: passthrough`, to port 6360, or keep TLS in Caddy with `tls: terminate` to the plain LDAP port 3890.

## Example: Postfix and Dovecot

```yaml
services:
  postfix:
    # ...
    volumes:
      - ./_data/certs/mail.example.com:/etc/ssl/mail:ro
    labels:
      spaas.backup: files
      spaas.tls.name: mail.example.com,smtp.example.com
      spaas.tls.dir: /etc/ssl/mail
      spaas.tls.reload: '["postfix", "reload"]'
  dovecot:
    # ...
    volumes:
      - ./_data/certs/imap.example.com:/etc/ssl/imap:ro
    labels:
      spaas.backup: files
      spaas.tls.name: imap.example.com
      spaas.tls.dir: /etc/ssl/imap
      spaas.tls.reload: '["doveadm", "reload"]'
```

Postfix: `smtpd_tls_chain_files = /etc/ssl/mail/privkey.pem, /etc/ssl/mail/fullchain.pem`. Dovecot:
`ssl_cert = </etc/ssl/imap/fullchain.pem`, `ssl_key = </etc/ssl/imap/privkey.pem`. Both reread the files on reload,
so connections in progress are not dropped.

## Reload or restart?

Use a reload command when the application can reread its certificate without dropping connections (nginx, Postfix,
Dovecot, HAProxy). The command is a JSON list of words without shell characters, run with `docker compose exec -T`.
In a catalogue template it has the same restrictions as [backup hooks](templates.md#backup-hooks). Leave it out when
the application reads the certificate only at start (slapd, many databases); the container is then restarted, and only
when the certificate actually changed.
