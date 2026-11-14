// @ts-check
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import sitemap from '@astrojs/sitemap';

// Vlastita domena: promijeniti `site` i `base` (i dodati public/CNAME).
export default defineConfig({
	site: 'https://slavus.github.io',
	base: '/spaas',
	trailingSlash: 'always',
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
			components: {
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
