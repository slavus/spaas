# Nodes

A node is any Linux server in the cluster. The gateway is a node too; the others are workers, which run services. They
need only a supported operating system (the same list as the gateway) and sshd that lets root in, with a key or a
one-time password, because spaas prepares them itself. Workers talk to the gateway over WireGuard (or a Swarm overlay,
see [Network](network.md)), never to each other over SSH. [Architecture and concepts](architecture.md) shows how
they fit together.

## Adding a node

Nodes → **Add node** opens a wizard with three steps: **1. Access**, **2. Profiles** and **3. Run**.

![The first step of the add node wizard: a new server that spaas provisions or an already prepared server, with the name, address and SSH user.](screen:node-wizard)

**1. Access.** Choose **new server: spaas provisions it** for a fresh VPS. (For a server that already runs things,
see [Adopting an existing server](adopt-server.md).) Enter the **Node name**, the **Address** and the SSH port, then
pick the **First access**:

- **one-time root password**: used once to install the controller's key, never stored;
- **the controller key is already on the node**: you added the **Controller key** to `/root/.ssh/authorized_keys`
  yourself.

Compare the **Host key fingerprint** with the one on the server (`ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`)
and confirm. If it does not match, stop: someone may be between the controller and the node. Add **Labels** such as
`zone=fsn` if you want to group nodes.

**2. Profiles.** The node profiles to apply, merged in order (later ones override), plus **Extra packages** and an
**Own script** for this node only. The step shows the generated script `bootstrap/<node>.sh`. See
[Node profiles](profiles.md).

**3. Run.** **Provision node** starts a job: cluster keys, package repositories and updates, Docker, sshd, fail2ban,
firewall, WireGuard, then `spaas-node`. After
it, password login is off and only the controller's key and the cluster's keys work. The host key fingerprint goes into
git and is checked on every connection. If a step fails, **Resume provisioning** continues from that step.

## The node page

![The front panel of node-1 drawn as a server chassis, with its addresses, status lights and CPU, RAM and disk gauges.](screen:node-chassis)

The tabs are **Overview**, **System and updates**, **Security** and **Profile**. Adopted servers also get
**Hardening** and **Adoption**. Overview shows the front panel, the charts and the services on the node.

**Take no new services** keeps the node out of the recommendations in the new service wizard. Existing services stay
where they are, and you can still pick the node by hand.

## Profiles and drift

Every 6 hours the controller checks each node against its profiles. A node that deviates shows **deviates** in the
**Nodes** list and the differences on its **Profile** tab. You can accept a deviation into git (it is written into
`nodes/<node>.yml`) or **Overwrite (apply the profile again)**. **Dry run** shows what applying the profile would change
before you do it.

## OS updates

**System and updates** lists the available packages, with security updates marked, the running kernel and whether a
reboot is needed. The controller checks every 6 hours; **Check now** checks at once.

**Update OS** on one node, or on several from the **Nodes** list, runs a job. For each node:

1. optionally **back up all services on the node**;
2. install the updates;
3. reboot if needed and if the reboot policy allows it (**only if needed**, **never**, or **in the node's window**);
4. wait for SSH, WireGuard and a health check of every service.

Nodes without services go first, then nodes with services, and the gateway last and alone. If a service fails its health
check, the job stops and the remaining nodes are not touched. A reboot takes the node's services down for one to three
minutes, because services are not replicated.

## Security

The **Security** tab runs checks over SSH: sshd, fail2ban, the firewall, SELinux or AppArmor, automatic updates,
Docker ports, the kernel and time sync. It also lists the cluster's SSH keys on the node and current fail2ban bans,
each with an **unblock** button.

## Agent mode

By default the controller reads a node's metrics over SSH once a minute. In agent mode the node pushes metrics every 5
seconds and container events immediately over WireGuard. Commands still go over SSH. Switch it on the node's
**System and updates** tab under **Operating mode**. Details are in [Agent mode](agent.md).
