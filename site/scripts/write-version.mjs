// Upisuje verziju uputa u src/data/version.ts: `git describe --tags` ili `dev`.
import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';

let version = 'dev';
try {
	version = execFileSync('git', ['describe', '--tags', '--abbrev=0'], { stdio: ['ignore', 'pipe', 'ignore'] })
		.toString()
		.trim() || 'dev';
} catch {
	// nema tagova ni gita: ostaje dev
}
const target = new URL('../src/data/version.ts', import.meta.url);
writeFileSync(target, `// Generirano (scripts/write-version.mjs), ne uređivati.\nexport const DOCS_VERSION = ${JSON.stringify(version)};\n`);
console.log(`docs version: ${version}`);
