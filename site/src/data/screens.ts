// Generirano iz site/screenshots.yml (node scripts/screenshots.mjs --data); ne uređivati ručno.
import type { ImageMetadata } from 'astro';
import login from '../assets/screens/login.png';
import topology from '../assets/screens/topology.png';
import topologyDark from '../assets/screens/topology-dark.png';
import services from '../assets/screens/services.png';
import servicesDark from '../assets/screens/services-dark.png';
import serviceDetail from '../assets/screens/service-detail.png';
import deployDiff from '../assets/screens/deploy-diff.png';
import routes from '../assets/screens/routes.png';
import backups from '../assets/screens/backups.png';
import restore from '../assets/screens/restore.png';
import upgrades from '../assets/screens/upgrades.png';
import usersRights from '../assets/screens/users-rights.png';
import metricsNode from '../assets/screens/metrics-node.png';
import metricsNodeDark from '../assets/screens/metrics-node-dark.png';
import metricsService from '../assets/screens/metrics-service.png';
import logsLive from '../assets/screens/logs-live.png';
import alerts from '../assets/screens/alerts.png';
import clusterSettings from '../assets/screens/cluster-settings.png';
import networkSwarm from '../assets/screens/network-swarm.png';
import nodeChassis from '../assets/screens/node-chassis.png';
import nodeWizard from '../assets/screens/node-wizard.png';
import adoptServer from '../assets/screens/adopt-server.png';
import commandPalette from '../assets/screens/command-palette.png';
import setupWizard from '../assets/screens/setup-wizard.png';
import selfUpgrade from '../assets/screens/self-upgrade.png';

export const screens: Record<string, { src: ImageMetadata; alt: string; width: number; height: number; theme: 'light' | 'dark' }> = {
	'login': { src: login, alt: "The spaas sign-in page with a username and password form, the username field filled in with ana.", width: 1280, height: 800, theme: 'light' },
	'topology': { src: topology, alt: "The overview page with the cluster topology. Caddy on the edge node routes the internet to node-1 (api, docs, postgres, web) and node-2 (garage, mail) over WireGuard; api has a yellow drift frame.", width: 1440, height: 900, theme: 'light' },
	'topology-dark': { src: topologyDark, alt: "The overview page with the cluster topology. Caddy on the edge node routes the internet to node-1 (api, docs, postgres, web) and node-2 (garage, mail) over WireGuard; api has a yellow drift frame.", width: 1440, height: 900, theme: 'dark' },
	'services': { src: services, alt: "The services list for northwind.example with six services, their containers, node, domain, last backup and state. api is in drift, docs is stopped, postgres has an upgrade available.", width: 1440, height: 680, theme: 'light' },
	'services-dark': { src: servicesDark, alt: "The services list for northwind.example with six services, their containers, node, domain, last backup and state. api is in drift, docs is stopped, postgres has an upgrade available.", width: 1440, height: 680, theme: 'dark' },
	'service-detail': { src: serviceDetail, alt: "The web service page. CPU, RAM and request charts for the last 24 hours, the nginx container with its limits, the generated Caddy route and the size of the data on disk.", width: 1440, height: 1000, theme: 'light' },
	'deploy-diff': { src: deployDiff, alt: "The api service page warning that the state on the node differs from git, with a diff of compose.yml and buttons to accept the change into git or overwrite it.", width: 1440, height: 900, theme: 'light' },
	'routes': { src: routes, alt: "The traffic page for Caddy on the edge. Requests per second and the 5xx rate over 24 hours, and a table of routes with domain, service, upstream address and a 60 minute sparkline.", width: 1440, height: 900, theme: 'light' },
	'backups': { src: backups, alt: "The backups page listing every service with its backup mode, last successful backup, number of snapshots, verification and retention.", width: 1440, height: 900, theme: 'light' },
	'restore': { src: restore, alt: "The snapshot list of the postgres service with a month of daily backups, their size, duration and image, one failed attempt, two snapshots verified by a test restore, and a restore link on each row.", width: 1440, height: 760, theme: 'light' },
	'upgrades': { src: upgrades, alt: "The upgrade tab of the postgres service offering newer image tags than postgres:16.4-alpine, with a backup taken before the upgrade.", width: 1440, height: 720, theme: 'light' },
	'users-rights': { src: usersRights, alt: "The users settings page listing local accounts with their roles and scopes, MFA, SSH key and last login. Marko has developer rights on web and api only, ops-bot is read-only.", width: 1440, height: 900, theme: 'light' },
	'metrics-node': { src: metricsNode, alt: "The node-1 page with its front panel showing CPU, RAM and disk use, and CPU and RAM charts for the last 24 hours against the 75 percent threshold.", width: 1440, height: 900, theme: 'light' },
	'metrics-node-dark': { src: metricsNodeDark, alt: "The node-1 page with its front panel showing CPU, RAM and disk use, and CPU and RAM charts for the last 24 hours against the 75 percent threshold.", width: 1440, height: 900, theme: 'dark' },
	'metrics-service': { src: metricsService, alt: "Seven days of CPU, RAM and request charts for the web service, with the daily rhythm of the traffic and the container limits.", width: 1300, height: 215, theme: 'light' },
	'logs-live': { src: logsLive, alt: "The logs tab of the web service following the nginx container log live, with timestamps and the container name on every line.", width: 1440, height: 900, theme: 'light' },
	'alerts': { src: alerts, alt: "Monitoring settings with the notification rules, the lowest severity, the kinds of attention items that are always sent, and the reminder interval.", width: 1440, height: 900, theme: 'light' },
	'cluster-settings': { src: clusterSettings, alt: "Cluster settings for northwind.example with the base domain, ACME email and default language on the left, and the git remote, container runtime and network on the right.", width: 1440, height: 900, theme: 'light' },
	'network-swarm': { src: networkSwarm, alt: "The network settings with Swarm overlay selected as the network between nodes, and a note that services stay plain compose and switching back to WireGuard works at any time.", width: 640, height: 230, theme: 'light' },
	'node-chassis': { src: nodeChassis, alt: "The front panel of node-1 drawn as a server chassis, with its addresses, status lights and CPU, RAM and disk gauges.", width: 1280, height: 206, theme: 'light' },
	'node-wizard': { src: nodeWizard, alt: "The first step of the add node wizard, choosing between a new server that spaas provisions and an already prepared server, with the name, address and SSH user.", width: 1440, height: 900, theme: 'light' },
	'adopt-server': { src: adoptServer, alt: "The add node wizard set to an already prepared server, so spaas adopts an existing machine without changing it, with its name, address and SSH user.", width: 1440, height: 900, theme: 'light' },
	'command-palette': { src: commandPalette, alt: "The command palette opened with Ctrl K over the overview page, filtered to services, nodes and pages that match \"pos\".", width: 1440, height: 900, theme: 'light' },
	'setup-wizard': { src: setupWizard, alt: "The first step of the setup wizard after install.sh, asking for the base domain and the email for Let's Encrypt, with five steps listed at the top.", width: 1280, height: 800, theme: 'light' },
	'self-upgrade': { src: selfUpgrade, alt: "The spaas version panel in cluster settings showing the current version, the controller image and a newer release found in the registry, ready to upgrade with a backup and automatic rollback.", width: 610, height: 304, theme: 'light' },
};
