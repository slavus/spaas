// Prepisuje docs/guide/*.md u Starlightov sadržaj (src/content/docs/docs/guide/, generirano, u .gitignore).
// - prvi `# Naslov` → frontmatter `title`, prvi odlomak → `description` (≤ 160 znakova);
// - `x.md#sidro` → `<base>docs/guide/x/#sidro`, ostale relativne poveznice → GitHub (blob/main);
// - slike samo kao `![alt](screen:<id>)` iz screenshot manifesta (Task 4b); sve ostalo je greška.
import { mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { join, posix, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

export const REPO_BLOB = 'https://github.com/slavus/spaas/blob/main/';
const GUIDE_DIR = 'docs/guide';
const DESCRIPTION_MAX = 160;

/** Slug naslova kao u Starlightu (github-slugger) za ASCII naslove: mala slova, bez interpunkcije, razmak → `-`. */
export function slugify(text) {
	return text
		.toLowerCase()
		.replace(/[^\p{L}\p{N}\p{M}\s_-]/gu, '')
		.replace(/\s/g, '-');
}

/** Dijeli tekst na retke s oznakom jesu li unutar ograđenog bloka koda. */
function linesWithFence(text) {
	let fence = null;
	return text.split('\n').map((line) => {
		const m = line.match(/^\s*(`{3,}|~{3,})/);
		if (m && (!fence || m[1][0] === fence[0] && m[1].length >= fence.length)) {
			fence = fence ? null : m[1];
			return { line, code: true };
		}
		return { line, code: !!fence };
	});
}

/** Čisti inline markdown za opis: poveznice → tekst, bez naglasaka i backtickova. */
function plain(md) {
	return md
		.replace(/!\[[^\]]*\]\([^)]*\)/g, '')
		.replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
		.replace(/[`*_]/g, '')
		.replace(/\s+/g, ' ')
		.trim();
}

function shorten(text, max) {
	if (text.length <= max) return text;
	const cut = text.slice(0, max - 1);
	return `${cut.slice(0, cut.lastIndexOf(' ')).replace(/[\s,;:.]+$/, '')}…`;
}

/** Prepisuje jedan cilj poveznice ili slike; `null` znači ostaviti kako jest. */
function rewriteTarget(target, { image, base, screens, file, outDir }) {
	if (image) {
		const id = target.match(/^screen:(.+)$/)?.[1];
		if (!id) throw new Error(`${file}: ${target}: slike samo kroz screen:<id> iz screenshot manifesta`);
		const screen = screens[id];
		if (!screen) throw new Error(`${file}: screen:${id} nije u screenshot manifestu (site/screenshots.yml, Task 4b)`);
		const rel = relative(outDir, screen.path).split('\\').join('/');
		return rel.startsWith('.') ? rel : `./${rel}`;
	}
	if (/^([a-z][a-z0-9+.-]*:|\/\/|#|\/)/i.test(target)) return null;
	const [path, hash] = target.split('#');
	const guide = path.match(/^([a-z0-9-]+)\.md$/i);
	if (guide) return `${base}docs/guide/${guide[1]}/${hash ? `#${hash}` : ''}`;
	const resolved = posix.normalize(posix.join(GUIDE_DIR, path));
	if (resolved.startsWith('..')) throw new Error(`${file}: ${target}: poveznica izvan repozitorija`);
	return `${REPO_BLOB}${resolved}${hash ? `#${hash}` : ''}`;
}

/** Pretvara jednu uputu; vraća { text, anchors }. */
export function convertGuide(source, ctx) {
	const lines = linesWithFence(source);
	let title;
	let description;
	const anchors = [];
	const seen = new Map();
	const body = [];
	let paragraph = null;
	for (const { line, code } of lines) {
		if (!code) {
			const h = line.match(/^(#{1,6})\s+(.*?)\s*#*\s*$/);
			if (h && h[1].length === 1 && title === undefined) {
				title = plain(h[2]);
				continue;
			}
			if (h) {
				let slug = slugify(plain(h[2]));
				const n = seen.get(slug) ?? 0;
				seen.set(slug, n + 1);
				if (n) slug = `${slug}-${n}`;
				anchors.push(slug);
			}
			if (title !== undefined && description === undefined) {
				if (line.trim() && !h && !/^\s*([-*+|>]|\d+\.)/.test(line)) (paragraph ??= []).push(line);
				else if (paragraph) description = plain(paragraph.join(' '));
			}
			body.push(
				line.replace(/(!?)\[([^\]]*)\]\(([^)\s]+)\)/g, (all, bang, label, target) => {
					const out = rewriteTarget(target, { ...ctx, image: !!bang });
					return out === null ? all : `${bang}[${label}](${out})`;
				}),
			);
		} else body.push(line);
	}
	if (title === undefined) throw new Error(`${ctx.file}: nema naslova "# ..."`);
	if (description === undefined && paragraph) description = plain(paragraph.join(' '));
	const fm = [
		'---',
		`title: ${JSON.stringify(title)}`,
		`description: ${JSON.stringify(shorten(description ?? title, DESCRIPTION_MAX))}`,
		'editUrl: false',
		'---',
		'',
		'<!-- Generirano iz docs/guide (site/scripts/sync-guide.mjs); ne uređivati ovdje. -->',
	];
	const text = `${fm.join('\n')}\n${body.join('\n').replace(/^\n+/, '\n')}`;
	return { text, anchors };
}

/**
 * @param {{ from: string, to: string, base: string, screens?: Record<string, { path: string }> }} opts
 *   `screens`: id → apsolutni put slike (iz site/screenshots.yml, `screenPaths`).
 * @returns {Promise<{ pages: string[], anchors: Map<string, string[]> }>}
 */
export async function syncGuide({ from, to, base, screens = {} }) {
	const names = readdirSync(from).filter((f) => f.endsWith('.md')).sort();
	const converted = await Promise.all(
		names.map(async (file) => {
			const source = await readFile(join(from, file), 'utf8');
			return [file.replace(/\.md$/, ''), convertGuide(source, { base, screens, file, outDir: to })];
		}),
	);
	rmSync(to, { recursive: true, force: true });
	mkdirSync(to, { recursive: true });
	const anchors = new Map();
	for (const [name, { text, anchors: a }] of converted) {
		writeFileSync(join(to, `${name}.md`), text);
		anchors.set(name, a);
	}
	return { pages: converted.map(([name]) => name), anchors };
}

/** Datoteke ispod `dir` koje zadovoljavaju `keep` (bez node_modules, build izlaza i skrivenih direktorija). */
function files(dir, keep) {
	return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
		const p = join(dir, e.name);
		if (e.isDirectory()) return /^(\.|node_modules$|build$|target$|dist$)/.test(e.name) ? [] : files(p, keep);
		return keep(p) ? [p] : [];
	});
}

/** Poveznice `docs/guide/<x>.md#<sidro>` iz install.sh, kontrolera i GUI-ja (Review Focus 3). */
export function codeGuideRefs(repo) {
	const sources = [
		join(repo, 'deploy/install/install.sh'),
		...files(join(repo, 'controller/src/main'), (p) => /\.(java|ts|js|svelte|json|properties|html)$/.test(p)),
	];
	const refs = [];
	for (const file of sources) {
		for (const m of readFileSync(file, 'utf8').matchAll(/docs\/guide\/([a-z0-9-]+)\.md(?:#([A-Za-z0-9_-]+))?/g))
			refs.push({ file: relative(repo, file), page: m[1], anchor: m[2] });
	}
	return refs;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const site = fileURLToPath(new URL('../', import.meta.url));
	const { loadManifest, screenPaths } = await import('./screenshots.mjs');
	const { pages } = await syncGuide({
		from: join(site, '../docs/guide'),
		to: join(site, 'src/content/docs/docs/guide'),
		base: '/spaas/',
		screens: screenPaths(loadManifest(join(site, 'screenshots.yml'))),
	});
	console.log(`sync-guide: ${pages.length} uputa → src/content/docs/docs/guide/`);
}
