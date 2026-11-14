// Press kit: site/public/press/spaas-press-kit.zip
//   spaas-press-kit/logo/        SVG logotipi (brand/logo, brand/favicon) i PNG (brand/export/png, social kartice)
//   spaas-press-kit/screenshots/ PNG iz demo klastera (src/assets/screens)
//   spaas-press-kit/{short,long,facts}.txt   tekstovi iz src/data/press.ts
//
//   node scripts/press-kit.mjs     (nakon scripts/social-cards.mjs)
//
// Datoteke dobivaju fiksni datum, pa je arhiva ista dok se ulaz ne promijeni.
import { execFileSync } from 'node:child_process';
import { cpSync, mkdirSync, mkdtempSync, readdirSync, rmSync, utimesSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { FACTS, LONG, SHORT } from '../src/data/press.ts';

const SITE = join(dirname(fileURLToPath(import.meta.url)), '..');
const REPO = join(SITE, '..');
const OUT = join(SITE, 'public/press/spaas-press-kit.zip');
const FIXED = new Date('2026-01-01T00:00:00Z');

const tmp = mkdtempSync(join(tmpdir(), 'spaas-press-'));
const kit = join(tmp, 'spaas-press-kit');
const copyDir = (from, to, test) => {
	mkdirSync(to, { recursive: true });
	for (const f of readdirSync(from).filter(test)) cpSync(join(from, f), join(to, f));
};
try {
	copyDir(join(REPO, 'brand/logo'), join(kit, 'logo'), (f) => f.endsWith('.svg'));
	copyDir(join(REPO, 'brand/favicon'), join(kit, 'logo'), (f) => f === 'app-icon.svg');
	copyDir(join(REPO, 'brand/export/png'), join(kit, 'logo'), (f) => /^icon-(192|512)\.png$/.test(f));
	cpSync(join(REPO, 'brand/github-social-preview.png'), join(kit, 'logo/social-card-1280x640.png'));
	cpSync(join(SITE, 'public/og/default.png'), join(kit, 'logo/social-card-1200x630.png'));
	copyDir(join(SITE, 'src/assets/screens'), join(kit, 'screenshots'), (f) => f.endsWith('.png'));
	writeFileSync(join(kit, 'short.txt'), `${SHORT}\n`);
	writeFileSync(join(kit, 'long.txt'), `${LONG}\n`);
	const width = Math.max(...FACTS.map(([k]) => k.length));
	writeFileSync(join(kit, 'facts.txt'), FACTS.map(([k, v]) => `${k.padEnd(width)}  ${v}`).join('\n') + '\n');

	const all = (d) => readdirSync(d, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? [...all(join(d, e.name)), join(d, e.name)] : [join(d, e.name)]));
	for (const p of [...all(kit), kit]) utimesSync(p, FIXED, FIXED);

	mkdirSync(dirname(OUT), { recursive: true });
	rmSync(OUT, { force: true });
	execFileSync('zip', ['-X', '-q', '-r', '-9', OUT, 'spaas-press-kit'], { cwd: tmp, env: { ...process.env, TZ: 'UTC' } });
	console.log(`press kit: ${OUT}`);
} finally {
	rmSync(tmp, { recursive: true, force: true });
}
