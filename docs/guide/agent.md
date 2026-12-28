# Agent mode

By default the controller reads metrics from each node over SSH every 60 seconds (`ssh` mode). In **agent** mode the
collector on the node (`spaas-metrics`, part of `spaas-node`) pushes a sample every 5 seconds and Docker container
events (`start`, `die`, `oom`, `health_status`) immediately, over WireGuard to the gateway. Commands always go over SSH,
in both modes.

## Requirements

- The node and the gateway have a wg IP (`NO_WG_IP` otherwise). The gateway itself cannot be in agent mode
  (`AGENT_NOT_ON_EDGE`): the controller runs there.
- The gateway publishes the agent listener: `${SPAAS_AGENT_BIND:-0.0.0.0}:${SPAAS_AGENT_PORT:-7080}` in
  `/apps/spaas/compose.yml`. Change the host port with `SPAAS_AGENT_PORT` in `/apps/spaas/.env` (`install.sh
  --agent-port`); the controller uses the same value in the URL it gives the nodes.
- The controller must see the *node's wg IP as the source address* of each request. Docker's DNAT on the gateway keeps
  it. It does *not* with the userland proxy only, `"iptables": false` in `daemon.json`, or rootless Docker: then every
  request is rejected (401), and switching to agent mode reports `AGENT_UNREACHABLE`.

## Switching

![The node-1 page with its front panel and CPU and RAM charts for the last 24 hours.](screen:metrics-node)

The node's **System and updates** tab shows the operating mode and, in agent mode, when the last push arrived.


In the node wizard choose **agent** under **Operating mode**, or on an existing node (tab **System and updates**) use **Switch to agent mode** (permission
`node.manage`; API `PUT /api/nodes/<node>/mode` with `{"mode": "agent", "expectedHead": …}`). One commit writes
`mode: agent` to `nodes/<node>.yml` and a new key to `secrets/agent/<node>.age`. A job then:

1. writes the key to `/etc/spaas/agent/key` on the node (0600, directory 0700) and sets `SPAAS_NODE`,
   `SPAAS_AGENT_URL=http://<gateway wg IP>:<agent port>` and `SPAAS_METRICS_INTERVAL=5` in `/etc/spaas/node/.env`;
2. recreates only the `spaas-metrics` container;
3. checks that the node reaches the listener;
4. waits up to 15 seconds for the first push.

If step 3 or 4 fails, the job reports `AGENT_UNREACHABLE` (for example NAT, clock or key). The node stays in agent
mode and metrics keep coming over SSH.

Switching back to `ssh` removes `mode`, the key in git and `/etc/spaas/agent/key`. To rotate a node's key, switch to
SSH and back to agent.

When the gateway firewall policy is not `deny`, the switch warns `AGENT_PORT_PUBLIC`: the port is reachable from the
internet (it only answers 401/404). Restrict it with your firewall, or set `SPAAS_AGENT_BIND=<gateway wg IP>` in
`/apps/spaas/.env`; then wg0 must exist before Docker starts, or the controller does not start.

## SSH fallback

While pushes arrive (the last one younger than 2 minutes), the controller still reads the node over SSH every
10 minutes to pick up samples whose push failed (`spaas.agent.ssh-fallback`). When pushes stop, the node is read every
60 seconds as in SSH mode. When pushes resume with missing samples (a gap of more than 1.5 sample intervals,
`spaas.metrics.sample-interval`), the node is read over SSH at once, so the samples it kept during the outage show up
within seconds. A sample is deleted on the node only after a successful push or SSH read, so a gateway outage
loses nothing.

The node list shows the mode, and the fourth LED on the node chassis shows whether pushes arrive.

## Protocol

The listener is a separate HTTP server in the controller (port 7080 in the container), not the GUI or API. It accepts
only:

- `POST /agent/v1/samples`: base64 of a gzip sample, at most 2 MiB (4 MiB unpacked);
- `POST /agent/v1/events`: JSON lines of Docker events, at most 256 KiB.

Each request carries `X-Spaas-Node`, `X-Spaas-Timestamp` (Unix seconds) and
`X-Spaas-Signature: v1=<hex HMAC-SHA256(key, timestamp + "." + body)>`. The controller rejects, without reading the
body when possible:

| Answer | When |
|---|---|
| 404 | Any other path |
| 401 | Unknown node, node not in agent mode, source IP is not the node's wg IP, timestamp more than 300 s off, wrong signature |
| 409 | The same request again (replay) |
| 413 | Body too large |
| 429 | More than 4 requests per second from one node |
| 503 | Too many bodies at once (8 in total, 2 per node) |

Connections from addresses that are not wg IPs of agent nodes are closed at once. The replay cache lives in memory,
and the last accepted timestamp of each node is kept in `_data/state/agent-last-ts`: after a controller restart a
request whose timestamp is not newer than that is refused with 409, so a captured request cannot be replayed.

The key is never in a process argument on the node: the collector computes the HMAC in the shell.

## Limits

The collector container is limited to 96 MB of memory, 0.25 CPU and 64 processes (the design target was 64 MB).
