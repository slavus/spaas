// Naslovnica (raspored C) nad izgrađenim dist/index.html (prvo `npm run build`) i nad pricing.yml.
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';
import { lintText } from '../scripts/copy-lint.mjs';

const distHome = fileURLToPath(new URL('../dist/index.html', import.meta.url));
assert.ok(existsSync(distHome), 'nema dist/index.html: prvo pokreni `npm run build`');
const html = readFileSync(distHome, 'utf8');
const pricing = parse(readFileSync(new URL('../src/data/pricing.yml', import.meta.url), 'utf8'));
const site = readFileSync(new URL('../src/data/site.ts', import.meta.url), 'utf8');
const constant = (name) => site.match(new RegExp(`export const ${name} =\\s*['"](.*)['"];`))[1];

const decode = (s) =>
	s
		.replace(/<[^>]+>/g, '')
		.replace(/&#39;|&#x27;|&apos;/g, "'")
		.replace(/&quot;/g, '"')
		.replace(/&amp;/g, '&')
		.replace(/&lt;/g, '<')
		.replace(/&gt;/g, '>')
		.replace(/\s+/g, ' ')
		.trim();
const textOf = (re) => {
	const m = html.match(re);
	return m ? decode(m[1]) : null;
};
const money = (n) => n.toFixed(2);

describe('home', () => {
	test('heroExactCopy', () => {
		const h1s = [...html.matchAll(/<h1\b[^>]*>([\s\S]*?)<\/h1>/g)];
		assert.equal(h1s.length, 1, 'točno jedan h1');
		assert.equal(decode(h1s[0][1]), constant('TAGLINE'));
		assert.equal(textOf(/<p class="hero-sub\b[^"]*"[^>]*>([\s\S]*?)<\/p>/), constant('SUBTITLE'));
		assert.equal(textOf(/<code class="cmd\b[^"]*"[^>]*>([\s\S]*?)<\/code>/), constant('INSTALL_CMD'));
	});

	test('pricingHasSourcesAndDate', () => {
		assert.match(pricing.checked, /^\d{4}-\d{2}-\d{2}$/);
		assert.equal(pricing.currency, 'EUR');
		assert.deepEqual(pricing.nodes.map((n) => n.name), ['edge', 'node-1', 'node-2']);
		for (const n of pricing.nodes) {
			assert.match(n.source, /^https:\/\/www\.(hetzner|netcup)\.com\//, `${n.name}: izvor`);
			assert.ok(n.provider && n.plan, `${n.name}: provider i plan`);
			for (const k of ['vcpu', 'ramGb', 'diskGb', 'monthly']) assert.ok(n[k] > 0, `${n.name}: ${k}`);
			assert.ok(Array.isArray(n.runs) && n.runs.length > 0, `${n.name}: runs`);
		}
	});

	test('frontPanelFromPricing', () => {
		const panel = textOf(/<section class="front-panel\b[^"]*"[^>]*>([\s\S]*?)<\/section>/);
		assert.ok(panel, 'nema prednje ploče');
		const units = [...html.matchAll(/<li class="unit\b[^"]*"[^>]*>([\s\S]*?)<\/li>/g)].map((m) => decode(m[1]));
		assert.equal(units.length, 3);
		pricing.nodes.forEach((n, i) => {
			assert.ok(units[i].includes(n.name), `${n.name}: ime`);
			for (const r of n.runs) assert.ok(units[i].includes(r), `${n.name}: ${r}`);
			assert.ok(units[i].includes(`€${money(n.monthly)}`), `${n.name}: cijena`);
		});
		const total = pricing.nodes.reduce((s, n) => s + n.monthly, 0);
		assert.equal(textOf(/<b class="total\b[^"]*"[^>]*>([\s\S]*?)<\/b>/), `€${money(total)}`);
		assert.ok(panel.includes(pricing.checked), 'datum provjere');
		for (const n of pricing.nodes) assert.ok(html.includes(`href="${n.source}"`), `izvor ${n.source}`);
	});

	test('frontPanelTotalNotOneBill', () => {
		// dva pružatelja (Hetzner i netcup) znače dva računa
		assert.ok(new Set(pricing.nodes.map((n) => n.provider)).size > 1);
		assert.doesNotMatch(textOf(/<p class="sum\b[^"]*"[^>]*>([\s\S]*?)<\/p>/), /\bbill\b/i);
	});

	test('pricingTermShown', () => {
		// netcup VPS cijena vrijedi uz ugovor od 12 mjeseci; rok piše u pricing.yml i na ploči
		const netcup = pricing.nodes.filter((n) => n.provider === 'netcup');
		assert.ok(netcup.length > 0);
		for (const n of netcup) assert.equal(n.term, '12-month term', `${n.name}: term`);
		const note = textOf(/<p class="note\b[^"]*"[^>]*>([\s\S]*?)<\/p>/);
		assert.ok(note.includes('netcup prices are for a 12-month term'), note);
	});

	test('installCmdBreaksOnlyAtSlashes', () => {
		const code = html.match(/<code class="cmd\b[^"]*"[^>]*>([\s\S]*?)<\/code>/)[1];
		// iza svakog „/“ putanje, ali ne unutar „https://“
		const wbr = /<wbr\b[^>]*>/g;
		assert.equal((code.match(wbr) ?? []).length, (constant('INSTALL_CMD').match(/[^/:]\//g) ?? []).length);
		assert.match(code, /[^/:]\/<wbr\b/);
		assert.doesNotMatch(code, /:\/<wbr|\/\/<wbr/);
		const css = readFileSync(new URL('../src/components/CopyCommand.astro', import.meta.url), 'utf8');
		const rule = css.match(/\.cmd \{([^}]*)\}/)[1];
		assert.doesNotMatch(rule, /overflow-wrap:\s*anywhere|word-break:\s*break-all/);
		assert.match(rule, /overflow-x:\s*auto/);
	});

	test('copyButtonInStaticHtml', () => {
		// gumb Copy dodan tek skriptom pomicao je hero i prednju ploču (CLS 0.18)
		const term = html.match(/<div class="term\b[^"]*"[^>]*data-copy-command[^>]*>([\s\S]*?)<\/div>/)[1];
		assert.match(term, /<button\b[^>]*data-copy-button[^>]*>Copy<\/button>/);
	});

	test('featureShotsOpenFullSize', () => {
		const shots = [...html.matchAll(/<figure class="shot\b[^"]*"[^>]*>([\s\S]*?)<\/figure>/g)].map((m) => m[1]);
		assert.ok(shots.length >= 7);
		for (const s of shots) assert.match(s, /^\s*<a\b[^>]*href="[^"]+\.png"/, s.slice(0, 200));
	});

	test('onlyOneEagerImage', () => {
		const imgs = [...html.matchAll(/<img\b[^>]*>/g)].map((m) => m[0]);
		assert.ok(imgs.length >= 7, 'screenshotovi mogućnosti');
		const eager = imgs.filter((i) => /loading="eager"/.test(i));
		assert.ok(eager.length <= 1, 'najviše jedna eager slika');
		for (const i of eager) assert.match(i, /fetchpriority="high"/);
		for (const i of imgs.filter((i) => !eager.includes(i))) assert.match(i, /loading="lazy"/, i);
		for (const i of imgs) {
			assert.match(i, /\bwidth="\d+"/, i);
			assert.match(i, /\bheight="\d+"/, i);
			assert.match(i, /\balt="[^"]+"/, i);
		}
	});

	test('faqHasNameQuestion', () => {
		const faq = textOf(/<section class="faq\b[^"]*"[^>]*>([\s\S]*?)<\/section>/);
		assert.ok(faq, 'nema FAQ-a');
		assert.ok(faq.includes('Why the name?'));
		assert.ok(faq.includes('simple PaaS'));
		assert.ok(faq.includes('Kubernetes for the frugal'));
		assert.ok(!decode(html.match(/<h1\b[^>]*>([\s\S]*?)<\/h1>/)[1]).includes('frugal'));
	});

	test('noForbiddenCopy', () => {
		const main = html.match(/<main\b[\s\S]*<\/main>/)[0];
		const text = main
			.replace(/<(script|style)\b[\s\S]*?<\/\1>/g, '')
			.replace(/<code\b[\s\S]*?<\/code>/g, '')
			.replace(/<\/(p|li|h\d|dd|dt|td|th|div|section)>/g, '\n\n');
		assert.deepEqual(lintText(decode(text.replace(/\n/g, '\u0000')).replace(/\u0000/g, '\n')), []);
	});
});
