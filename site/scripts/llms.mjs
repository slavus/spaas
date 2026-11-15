// llms.txt (https://llmstxt.org), llms-full.txt i .md kopije uputa za LLM agente.
// Izvor su upute koje je sync-guide.mjs već prepisao u src/content/docs/docs/guide/ (poveznice pod /spaas/).
import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

export const SITE_ROOT = 'https://slavus.github.io/spaas/';
const BASE = '/spaas/';

/** Redoslijed uputa: kako su navedene u bočnoj traci (astro.config.mjs), ostale abecedno na kraju. */
export function guideOrder(configText, names) {
	const listed = [...configText.matchAll(/'docs\/guide\/([a-z0-9-]+)'/g)].map((m) => m[1]).filter((n) => names.includes(n));
	return [...new Set(listed), ...names.filter((n) => !listed.includes(n)).sort()];
}

/** Frontmatter (title, description) i tijelo prepisane upute. */
function split(text) {
	const m = text.match(/^---\n([\s\S]*?)\n---\n/);
	const fm = Object.fromEntries(
		[...(m?.[1] ?? '').matchAll(/^(\w+):\s*(.*)$/gm)].map(([, k, v]) => [k, v.startsWith('"') ? JSON.parse(v) : v]),
	);
	return { title: fm.title, description: fm.description, body: text.slice(m ? m[0].length : 0) };
}

/** Markdown za agente: `# naslov`, apsolutne poveznice, bez slika i HTML komentara; kod ostaje netaknut. */
export function agentMarkdown(text) {
	const { title, body } = split(text);
	let fence = null;
	const out = body.split('\n').flatMap((line) => {
		const f = line.match(/^\s*(`{3,}|~{3,})/);
		if (f && (!fence || (f[1][0] === fence[0] && f[1].length >= fence.length))) {
			fence = fence ? null : f[1];
			return [line];
		}
		if (fence) return [line];
		if (/^<!--.*-->$/.test(line.trim())) return [];
		return [
			line
				.replace(/!\[([^\]]*)\]\([^)]*\)/g, '')
				.replace(/\]\((\/[^)\s]*)\)/g, (all, u) => (u.startsWith(BASE) ? `](${SITE_ROOT}${u.slice(BASE.length)})` : all)),
		];
	});
	const md = out.join('\n').replace(/\n{3,}/g, '\n\n').trim();
	return `# ${title}\n\n${md}\n`;
}

/** Upute redom bočne trake: { slug, title, description, markdown }. */
export function loadGuides(siteDir) {
	const dir = join(siteDir, 'src/content/docs/docs/guide');
	const names = readdirSync(dir).filter((f) => f.endsWith('.md')).map((f) => f.replace(/\.md$/, ''));
	const order = guideOrder(readFileSync(join(siteDir, 'astro.config.mjs'), 'utf8'), names);
	return order.map((slug) => {
		const text = readFileSync(join(dir, `${slug}.md`), 'utf8');
		return { slug, ...split(text), markdown: agentMarkdown(text) };
	});
}

export const SUMMARY =
	'spaas is a simple PaaS: keep Docker Compose in git and run it on a few cheap Linux servers, with a web GUI, no Kubernetes.';

export function llmsTxt(guides) {
	return [
		'# spaas',
		'',
		`> ${SUMMARY}`,
		'',
		'Each link below is the Markdown source of one guide. The HTML page for the same guide drops the `.md` suffix and ends with `/`.',
		`All guides in one file: ${SITE_ROOT}llms-full.txt`,
		'',
		'## Guides',
		'',
		...guides.map((g) => `- [${g.title}](${SITE_ROOT}docs/guide/${g.slug}.md): ${g.description}`),
		'',
		'## Optional',
		'',
		`- [All guides in one file](${SITE_ROOT}llms-full.txt): every guide above, concatenated`,
		`- [Reference](${SITE_ROOT}reference/): file formats (cluster.yml, node.yml, app.yml), error codes, ports, install.sh`,
		`- [Examples](${SITE_ROOT}examples/): worked setups`,
		'- [Source code](https://github.com/slavus/spaas): AGENTS.md in the repository root describes how to work on the code',
		'',
	].join('\n');
}

export function llmsFullTxt(guides) {
	const parts = guides.map((g) => `${g.markdown.trim()}\n\nSource: ${SITE_ROOT}docs/guide/${g.slug}/\n`);
	return `# spaas documentation\n\n> ${SUMMARY}\n\n${parts.join('\n---\n\n')}`;
}
