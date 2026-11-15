// llms.txt, llms-full.txt i .md kopije uputa za LLM agente (llmstxt.org) nad izgrađenim dist/ (prvo `npm run build`).
import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { agentMarkdown, guideOrder } from '../scripts/llms.mjs';

const dist = fileURLToPath(new URL('../dist/', import.meta.url));
const guideDir = fileURLToPath(new URL('../../docs/guide/', import.meta.url));
const ROOT = 'https://slavus.github.io/spaas/';
const guides = readdirSync(guideDir).filter((f) => f.endsWith('.md')).map((f) => f.replace(/\.md$/, ''));
const read = (p) => {
	assert.ok(existsSync(join(dist, p)), `nema dist/${p}: prvo pokreni \`npm run build\``);
	return readFileSync(join(dist, p), 'utf8');
};
const titleOf = (g) => readFileSync(join(guideDir, `${g}.md`), 'utf8').match(/^# (.+)$/m)[1].replace(/[`*_]/g, '');

test('guideOrderFollowsSidebarThenRest', () => {
	const config = "items: ['docs/guide/install', 'docs/guide/agent']";
	assert.deepEqual(guideOrder(config, ['agent', 'zeta', 'install']), ['install', 'agent', 'zeta']);
});

test('agentMarkdownIsPlainWithAbsoluteLinks', () => {
	const src = '---\ntitle: "T"\ndescription: "D"\neditUrl: false\n---\n\n<!-- gen -->\n\nSee [N](/spaas/docs/guide/nodes/#a).\n\n![Alt text.](../../x.png)\n\n```\n[k](/spaas/x)\n```\n';
	const md = agentMarkdown(src);
	assert.match(md, /^# T\n\nSee /);
	assert.ok(md.includes(`[N](${ROOT}docs/guide/nodes/#a)`));
	assert.ok(!md.includes('<!--') && !md.includes('x.png') && !md.includes('editUrl'));
	assert.ok(md.includes('[k](/spaas/x)'), 'kod se ne mijenja');
});

test('llmsTxtListsEveryGuide', () => {
	const txt = read('llms.txt');
	assert.match(txt, /^# spaas\n\n> .+/);
	for (const g of guides) assert.ok(txt.includes(`](${ROOT}docs/guide/${g}.md)`), `llms.txt nema ${g}`);
	assert.ok(txt.includes(`${ROOT}llms-full.txt`));
});

test('llmsTxtLinksResolve', () => {
	const txt = read('llms.txt');
	const links = [...txt.matchAll(/\]\((https:[^)\s]+)\)/g)].map((m) => m[1]).filter((u) => u.startsWith(ROOT));
	assert.ok(links.length >= guides.length);
	for (const u of links) {
		const p = u.slice(ROOT.length).split('#')[0];
		assert.ok(existsSync(join(dist, p.endsWith('/') ? `${p}index.html` : p)), `ne postoji ${u}`);
	}
});

test('llmsFullContainsEveryGuide', () => {
	const full = read('llms-full.txt');
	for (const g of guides) {
		assert.ok(full.includes(`# ${titleOf(g)}`), `llms-full.txt nema naslova ${g}`);
		assert.ok(full.includes(`Source: ${ROOT}docs/guide/${g}/`), `llms-full.txt nema izvora ${g}`);
		assert.equal(read(`docs/guide/${g}.md`).split('\n')[0], `# ${titleOf(g)}`);
	}
});
