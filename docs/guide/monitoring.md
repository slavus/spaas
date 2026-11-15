# Monitoring

spaas collects CPU, RAM, disk and network of every node, CPU and RAM of every service, and request rates from Caddy.
It keeps them on the controller, draws them in the GUI and sends a notification when something needs you. There is no
Prometheus or Grafana to run.

## Where the numbers come from

Every node runs a small collector, `spaas-metrics`, next to `spaas-node`. By default the controller reads its samples
over SSH once a minute. In [agent mode](agent.md) the node pushes them every 5 seconds over WireGuard instead.
Requests per second and latency come from Caddy's own metrics on the gateway. Directory sizes are measured with `du`
every 30 minutes.

## Nodes

The node page starts with a front panel of the server: addresses, status lights and gauges for CPU, RAM and disk.
Below are CPU and RAM charts for the last 24 hours with the threshold drawn in.

![The node-1 page with its front panel and CPU and RAM charts for the last 24 hours against the 75 percent threshold.](screen:metrics-node)

The **Nodes** list shows the same numbers for all nodes at once and can be sorted by load, free RAM or attention.

## Services

The **Overview** tab of a service has CPU, RAM and request charts. The range buttons above the charts go from the last
hour to several days. CPU and RAM are shown against the container limits when the service has them.

![Seven days of CPU, RAM and request charts for the web service, with the daily rhythm of the traffic.](screen:metrics-service)

## Thresholds

Settings → **Monitoring** sets when a node goes to **needs attention**:

| Threshold | Default |
|---|---|
| CPU, average over the CPU window | 75 % over 5 minutes |
| RAM | 75 % |
| disk | 75 % |
| disk critical (an error, not a warning) | 90 % |

**Add override** sets different thresholds for one node, for example a database server that is supposed to use most
of its RAM. The settings are stored in `cluster/monitoring.yml`.

## Notifications

![Monitoring settings with the notification rules, the lowest severity, the kinds that are always sent and the reminder interval.](screen:alerts)

Notifications go out by email, by webhook, or both. What gets sent:

- **Lowest severity**: **error** by default, so warnings stay in the GUI. **off** turns notifications off.
- **Kinds**: these go out whatever their severity. By default: node CPU, RAM and disk over the threshold, a
  certificate close to expiry, and a late backup.
- **Reminder (hours)**: an open item is sent again after 24 hours by default; 0 means no reminder.
- **Resolved**: a message also when the item goes away. On by default.

For email, turn on **send email** and fill in the **SMTP server**, port, security, user, **Sender** and
**Recipients**. For a webhook, enter the **Webhook URL** and pick **JSON (generic)** or **text**. With a **Signing
secret** every request carries an HMAC-SHA256 signature in the `X-Spaas-Signature` header.

The SMTP password, the webhook URL and the signing secret are stored encrypted in `secrets/notify.age`, not in
`monitoring.yml`. Notifications go only to public addresses; list internal hosts under **allowed internal recipients**
if your mail server is on a private network.

**Send a test email** and **Send a test webhook** use the saved settings. **recent deliveries** shows what was sent
and whether it worked.

A notification lists every attention item in the cluster, including service names and domains some users cannot see
in the GUI. Send it only to people you trust.

## Logs

The **Logs** tab of a service follows the container logs live, with a timestamp and the container name on every line.

![The logs tab of the web service following the nginx container log live.](screen:logs-live)

Pick one container or **all containers**, and type in **filter…** to show only matching lines. Following stops after
30 minutes, or when the browser tab has been hidden for more than 5 minutes; **resume** starts it again. The page also
shows the `docker compose ... logs -f` command that gives the same output on the node.
