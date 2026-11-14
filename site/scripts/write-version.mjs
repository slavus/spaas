// Upisuje verziju uputa u src/data/version.ts. U CI-ju na tagu v* (checkout je plitak, bez tagova) to je
// GITHUB_REF_NAME; inače `git describe --tags` ili `dev`.
import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const VERSION_TAG = /^v\d+(\.\d+)*([-.+][\w.-]+)?$/;

const gitDescribe = () =>
	execFileSync('git', ['describe', '--tags', '--abbrev=0'], { stdio: ['ignore', 'pipe', 'ignore'] }).toString().trim();

/** Verzija za podnožje: tag iz GitHub Actionsa, pa git describe, pa `dev`. */
export function resolveVersion(env = process.env, describe = gitDescribe) {
	if (env.GITHUB_REF_TYPE === 'tag' && VERSION_TAG.test(env.GITHUB_REF_NAME ?? '')) return env.GITHUB_REF_NAME;
	try {
		return describe() || 'dev';
	} catch {
		return 'dev'; // nema tagova ni gita
	}
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const version = resolveVersion();
	const target = new URL('../src/data/version.ts', import.meta.url);
	writeFileSync(target, `// Generirano (scripts/write-version.mjs), ne uređivati.\nexport const DOCS_VERSION = ${JSON.stringify(version)};\n`);
	console.log(`docs version: ${version}`);
}
