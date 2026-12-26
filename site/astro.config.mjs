// @ts-check
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import sitemap from '@astrojs/sitemap';

// Vlastita domena: promijeniti `site` i `base` (i dodati public/CNAME).
export default defineConfig({
	site: 'https://slavus.github.io',
	base: '/spaas',
	trailingSlash: 'always',
	// Starlight do 0.43 je sam namještao :where(); site.css računa s tom (niskom) specifičnošću
	scopedStyleStrategy: 'where',
	integrations: [
		starlight({
			title: 'spaas',
			description:
				'spaas is a simple PaaS: keep Docker Compose in git and run it on a few cheap Linux servers, with a web GUI, no Kubernetes.',
			favicon: '/favicon.svg',
			disable404Route: true,
			credits: false,
			customCss: [
				'@fontsource/jetbrains-mono/latin-400.css',
				'@fontsource/jetbrains-mono/latin-700.css',
				'@fontsource/barlow-condensed/latin-700.css',
				'./src/styles/tokens.css',
				'./src/styles/site.css',
			],
			sidebar: [
				{
					label: 'Getting started',
					items: ['docs', 'docs/guide/architecture', 'docs/guide/getting-started', 'docs/guide/install', 'docs/guide/gui-tour', 'docs/guide/repo-format'],
				},
				{
					label: 'Guides',
					items: [
						'docs/guide/services',
						'docs/guide/domains-routes',
						'docs/guide/caddy',
						'docs/guide/tls-delivery',
						'docs/guide/backup-restore',
						'docs/guide/service-upgrades',
						'docs/guide/users-access',
						'docs/guide/ldap',
						'docs/guide/monitoring',
						'docs/guide/nodes',
						'docs/guide/adopt-server',
						'docs/guide/profiles',
						'docs/guide/templates',
						'docs/guide/network',
						'docs/guide/agent',
						'docs/guide/translations',
					],
				},
				{
					label: 'Operations',
					items: [
						'docs/guide/maintenance',
						'docs/guide/upgrade',
						'docs/guide/manual-operation',
						'docs/guide/release',
						'docs/guide/where-to-run',
						'changelog',
					],
				},
				{ label: 'Development', items: ['docs/guide/development'] },
				{ label: 'Examples', items: [{ autogenerate: { directory: 'examples' } }] },
				{ label: 'Reference', items: [{ autogenerate: { directory: 'reference' } }] },
			],
			components: {
				Hero: './src/components/home/Hero.astro',
				Head: './src/components/Head.astro',
				ThemeProvider: './src/components/ThemeProvider.astro',
				SiteTitle: './src/components/SiteTitle.astro',
				SocialIcons: './src/components/SocialIcons.astro',
				Footer: './src/components/Footer.astro',
			},
		}),
		sitemap(),
	],
});
