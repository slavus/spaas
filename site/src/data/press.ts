// Tekstovi press kita: jedini izvor za site/src/pages/press.astro i site/scripts/press-kit.mjs (short.txt, long.txt, facts.txt).
import { AUTHOR, LICENSE, NAME, SITE_ROOT, REPO_URL } from './site.ts';

/** Jedna rečenica, najviše 160 znakova. */
export const SHORT =
	'spaas is a simple PaaS that runs Docker Compose services from a git repository on a few cheap Linux servers, with a web GUI.';

/** Jedan odlomak. */
export const LONG =
	'spaas is a small, self-hosted platform for people who want a cluster without running Kubernetes. ' +
	'You keep plain Docker Compose files in a git repository, and one controller on a gateway server deploys them to a few ' +
	'Linux servers over SSH. It routes HTTPS through Caddy, links the servers with WireGuard, backs services up with restic ' +
	'and shows metrics, logs and drift from git in a web GUI available in 12 languages. Everything it manages stays plain ' +
	'files and plain compose projects, so you can always take over by hand. spaas is open source under the Apache 2.0 ' +
	'license and sends no telemetry.';

export const FACTS: [string, string][] = [
	['Name', `${NAME} (simple PaaS)`],
	['What it is', 'Self-hosted platform for Docker Compose services on your own servers'],
	['License', LICENSE],
	['Written in', 'Java 25 with Quarkus (controller), SvelteKit with Svelte 5 (GUI)'],
	['Servers', 'Ubuntu 22.04 and 24.04, Debian 12, Rocky Linux and AlmaLinux 9; amd64 and arm64'],
	['GUI languages', '12'],
	['Author', `${AUTHOR} on GitHub`],
	['Website', SITE_ROOT],
	['Source', REPO_URL],
];

export const COLORS: { name: string; token: string; hex: string; use: string }[] = [
	{ name: 'Orange', token: '--or', hex: '#ff5b1f', use: 'Accent and anything live. Use sparingly.' },
	{ name: 'Ink', token: '--ink', hex: '#1b232d', use: 'Text and the mark on light backgrounds' },
	{ name: 'Screen', token: '--scr', hex: '#16202b', use: 'Dark backgrounds' },
	{ name: 'Screen text', token: '--scrtx', hex: '#d5dee7', use: 'The mark and text on dark backgrounds' },
	{ name: 'Background', token: '--bg', hex: '#dde1e5', use: 'Light backgrounds' },
	{ name: 'Muted', token: '--mu', hex: '#66717e', use: 'Secondary text' },
];

export const FONTS = [
	{ name: 'Barlow Condensed', weight: '700', use: 'Wordmark and headings', url: 'https://fonts.google.com/specimen/Barlow+Condensed' },
	{ name: 'JetBrains Mono', weight: '400 to 600', use: 'Body text and the SIMPLE PAAS label', url: 'https://www.jetbrains.com/lp/mono/' },
];

export const KIT_PATH = 'press/spaas-press-kit.zip';
