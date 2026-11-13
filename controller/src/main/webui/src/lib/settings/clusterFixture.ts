import type { ClusterSettingsView } from '#lib/api.ts';

/** Postavke klastera za testove (lib i stranica). */
export const VIEW: ClusterSettingsView = {
	head: 'abc1234',
	name: 'test',
	baseDomain: 'apps.example.com',
	acmeEmail: 'ops@example.com',
	tlsMode: 'dns',
	dnsProvider: 'hetzner',
	dnsTokenSet: true,
	defaultLanguage: 'hr',
	network: 'wireguard',
	runtime: 'docker',
	nodes: [
		{ node: 'edge', dockerVersion: '28.1.1' },
		{ node: 'n2', dockerVersion: null }
	],
	git: {
		url: 'git@git.example.com:infra/klaster.git',
		head: 'abc1234',
		syncedAt: '2026-11-13T07:00:00Z',
		error: null
	},
	dnsProviders: [
		{
			id: 'hetzner',
			caddyName: 'hetzner',
			envKeys: ['DNS_API_TOKEN'],
			since: null
		},
		{
			id: 'cloudflare',
			caddyName: 'cloudflare',
			envKeys: ['DNS_API_TOKEN'],
			since: '0.6.0'
		},
		{
			id: 'route53',
			caddyName: 'route53',
			envKeys: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY', 'AWS_REGION'],
			since: '0.6.0'
		}
	],
	caddyImage: 'spaas/caddy:0.5.0',
	deployKey: 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJ spaas-control'
};
