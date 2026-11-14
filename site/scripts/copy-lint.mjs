// copy-lint: pravila teksta iz Global Constraints plana 10 (zabranjene fraze, emoji, najviše jedna em-crtica po odlomku).
// Ulaz: site/src/**/*.{md,mdx,astro}, docs/guide/*.md, README.md, marketing/**/*.md. Blokovi koda se preskaču.
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

export const BANNED = [
	'seamless',
	'effortless',
	'supercharge',
	'unleash',
	'empower',
	'next-gen',
	'game-changer',
	'revolutionize',
	'cutting-edge',
	'robust',
	'leverage',
	'elevate',
	'delve',
	"It's not just",
];

// Razmak i crtica su zamjenjivi ili izostavljeni (game changer, gamechanger), apostrof je neobavezan (Its not just).
const escape = (s) =>
	s
		.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
		.replace(/[- ]/g, '[- ]?')
		.replace(/'/g, "['’]?");
// Početak riječi; nastavci (seamlessly, empowering, leveraged) se također hvataju.
const BANNED_RE = new RegExp(`\\b(${BANNED.map(escape).join('|')})`, 'gi');
// Piktogrami (emoji); ©, ® i ™ su dopušteni.
const EMOJI_RE = /(?![©®™])\p{Extended_Pictographic}/gu;

/** Odlomci teksta (odvojeni praznim retkom), bez ograđenih blokova koda; s brojem prvog retka. */
export function paragraphs(text) {
	const out = [];
	let buf = [];
	let start = 0;
	let fence = null;
	const flush = () => {
		if (buf.length) out.push({ line: start, text: buf.join('\n') });
		buf = [];
	};
	text.split('\n').forEach((raw, i) => {
		const fenceMatch = raw.match(/^\s*(```|~~~)/);
		if (fence) {
			if (fenceMatch && fenceMatch[1] === fence) fence = null;
			return;
		}
		if (fenceMatch) {
			flush();
			fence = fenceMatch[1];
			return;
		}
		if (!raw.trim()) return flush();
		if (!buf.length) start = i + 1;
		buf.push(raw.replace(/`[^`]*`/g, '``'));
	});
	flush();
	return out;
}

/** Zadnji redak (1-based) frontmattera na početku datoteke, ili 0. */
function frontmatterEnd(text) {
	const lines = text.split('\n');
	if (lines[0]?.trim() !== '---') return 0;
	const end = lines.findIndex((l, i) => i > 0 && l.trim() === '---');
	return end < 0 ? 0 : end + 1;
}

// Vrijednosti HTML/JSX atributa (alt="…", title='…') ne ulaze u brojanje em-crtica.
const ATTR_RE = /\s[\w:@.-]+=("[^"]*"|'[^']*')/g;

/** Greške u tekstu: `{ rule, line, match }`. */
export function lintText(text) {
	const problems = [];
	const fmEnd = frontmatterEnd(text);
	for (const p of paragraphs(text)) {
		p.text.split('\n').forEach((l, i) => {
			for (const m of l.matchAll(BANNED_RE)) problems.push({ rule: 'banned-phrase', line: p.line + i, match: m[0] });
			for (const m of l.matchAll(EMOJI_RE)) problems.push({ rule: 'emoji', line: p.line + i, match: m[0] });
		});
		const prose = p.text
			.split('\n')
			.filter((_, i) => p.line + i > fmEnd)
			.join('\n')
			.replace(ATTR_RE, '');
		const dashes = prose.split('—').length - 1;
		if (dashes > 1) problems.push({ rule: 'em-dash', line: p.line, match: `${dashes} em-crtice u odlomku` });
	}
	return problems;
}

function walk(dir, test) {
	if (!existsSync(dir)) return [];
	return readdirSync(dir).flatMap((name) => {
		const p = join(dir, name);
		if (name === 'node_modules') return [];
		return statSync(p).isDirectory() ? walk(p, test) : test(p) ? [p] : [];
	});
}

/** Zadane ulazne datoteke za korijen repoa. */
export function defaultInputs(repo) {
	return [
		...walk(join(repo, 'site/src'), (p) => /\.(md|mdx|astro)$/.test(p)),
		...walk(join(repo, 'docs/guide'), (p) => p.endsWith('.md') && !p.slice(join(repo, 'docs/guide').length + 1).includes('/')),
		...(existsSync(join(repo, 'README.md')) ? [join(repo, 'README.md')] : []),
		...walk(join(repo, 'marketing'), (p) => p.endsWith('.md')),
	];
}

export function lintFiles(files, root = process.cwd()) {
	return files.flatMap((f) => lintText(readFileSync(f, 'utf8')).map((p) => ({ file: relative(root, f), ...p })));
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const repo = fileURLToPath(new URL('../../', import.meta.url));
	const files = process.argv.length > 2 ? process.argv.slice(2) : defaultInputs(repo);
	const problems = lintFiles(files, repo);
	for (const p of problems) console.error(`${p.file}:${p.line}: ${p.rule}: ${p.match}`);
	if (problems.length) process.exit(1);
	console.log(`copy-lint: OK (${files.length} datoteka)`);
}
