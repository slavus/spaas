import { defineConfig } from 'vitest/config';
import adapter from '@sveltejs/adapter-static';
import { sveltekit } from '@sveltejs/kit/vite';
import { svelteTesting } from '@testing-library/svelte/vite';

export default defineConfig({
	plugins: [
		sveltekit({
			compilerOptions: {
				runes: ({ filename }) =>
					filename.split(/[/\\]/).includes('node_modules') ? undefined : true
			},
			// SPA: sve rute koje nisu datoteke služi index.html (Quinoa enable-spa-routing)
			adapter: adapter({ fallback: 'index.html' })
		}),
		svelteTesting()
	],
	server: {
		// quarkus:dev: Quinoa prosljeđuje na 127.0.0.1:5173; bez ovoga Vite sluša samo na ::1
		// SPAAS_DEV_GUI_HOST=0.0.0.0 (dev/stack/up.sh) za pristup GUI-ju s druge mašine
		host: (globalThis as { process?: { env: Record<string, string | undefined> } }).process?.env.SPAAS_DEV_GUI_HOST ?? '127.0.0.1',
		allowedHosts: true,
		port: 5173,
		strictPort: true,
		// Vert.x odbija sirove [ ] u putanji (/src/routes/services/[name]/...), pa se u dev načinu GUI otvara
		// izravno na :5173, a /api ide na Quarkus
		proxy: { '/api': 'http://localhost:8080' }
	},
	test: {
		environment: 'jsdom',
		include: ['src/**/*.test.ts'],
		// testovi čitaju tokens.css kao tekst (?raw); bez ovoga Vitest CSS isprazni
		css: { include: [/tokens\.css/] },
		setupFiles: ['./vitest-setup.ts']
	}
});
