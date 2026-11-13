import { describe, expect, it } from 'vitest';
import allowText from './allow-literals.txt?raw';

/** Sve komponente kao tekst (Vite `?raw`). */
const sources = import.meta.glob<string>('/src/**/*.svelte', { query: '?raw', import: 'default', eager: true });

/** Riječi koje smiju stajati u predlošku doslovno (nazivi, jedinice); jedna po retku, `#` je komentar. */
const ALLOWED = new Set(
	allowText
		.split('\n')
		.map((l) => l.replace(/#.*/, '').trim())
		.filter(Boolean)
);

/** Atributi koje korisnik čita (tooltip, upis, čitač zaslona). */
const TEXT_ATTRS = /\s(title|placeholder|aria-label|alt)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;

/** Zamjenjuje `{…}` izraze (s ugniježđenim zagradama) razmacima iste duljine, da retci ostanu na mjestu. */
function blankExpressions(markup: string): string {
	let out = '';
	let depth = 0;
	let quote: string | null = null;
	for (let i = 0; i < markup.length; i++) {
		const c = markup[i];
		if (depth === 0) {
			if (c === '{') {
				depth = 1;
				out += ' ';
			} else out += c;
			continue;
		}
		if (quote) {
			if (c === '\\') {
				out += markup[i + 1] === '\n' ? ' \n' : '  ';
				i++;
				continue;
			}
			if (c === quote) quote = null;
		} else if (c === '"' || c === "'" || c === '`') quote = c;
		else if (c === '{') depth++;
		else if (c === '}') depth--;
		out += c === '\n' ? '\n' : ' ';
	}
	return out;
}

/** Predložak bez `<script>`, `<style>` i komentara (zamijenjeni razmacima, retci ostaju). */
function markupOf(source: string): string {
	const blank = (m: string) => m.replace(/[^\n]/g, ' ');
	return source
		.replace(/<script[\s\S]*?<\/script>/g, blank)
		.replace(/<style[\s\S]*?<\/style>/g, blank)
		.replace(/<!--[\s\S]*?-->/g, blank);
}

/** Putanje, imena datoteka i ključevi (`services/x/.env`, `compose.yml`, `_data`, `age1…`) nisu tekst za prijevod. */
const TECHNICAL = /[/_\d…]|\.\p{L}/u;

/**
 * Je li komad teksta „zakucan“: ima riječ sa slovom koja nije tehnička (putanja, datoteka) ni iz
 * `allow-literals.txt`. HTML entiteti (`&nbsp;`) se ne broje.
 */
function isLiteral(text: string): boolean {
	return text
		.replace(/&#?\w+;/g, ' ')
		.split(/[\s·,:()]+/)
		.some((w) => /\p{L}/u.test(w) && !TECHNICAL.test(w) && !ALLOWED.has(w));
}

/** Nalazi u jednoj komponenti: `redak: tekst`. */
export function literalsIn(source: string): string[] {
	const markup = blankExpressions(markupOf(source));
	const lineOf = (i: number) => markup.slice(0, i).split('\n').length;
	const found: string[] = [];
	// tekstni čvorovi: sve izvan oznaka
	const textRe = />([^<>]+)</g;
	for (let m = textRe.exec(markup); m; m = textRe.exec(markup)) {
		const lead = m[1].length - m[1].trimStart().length;
		if (isLiteral(m[1])) found.push(`${lineOf(m.index + 1 + lead)}: ${m[1].trim()}`);
		textRe.lastIndex = m.index + m[0].length - 1;
	}
	// atributi koje korisnik čita
	const tagRe = /<[a-zA-Z][^<>]*>/g;
	for (let m = tagRe.exec(markup); m; m = tagRe.exec(markup)) {
		for (const a of m[0].matchAll(TEXT_ATTRS)) {
			const value = a[2] ?? a[3] ?? '';
			if (isLiteral(value)) found.push(`${lineOf(m.index + (a.index ?? 0))}: ${a[1]}="${value}"`);
		}
	}
	return found;
}

describe('noHardcodedText', () => {
	it('noLiteralTextInMarkup', () => {
		const files = Object.keys(sources);
		expect(files.length).toBeGreaterThan(50);
		const found = Object.entries(sources).flatMap(([file, text]) => literalsIn(text).map((f) => `${file}:${f}`));
		expect(found).toEqual([]);
	});

	it('detectsLiteralsAndIgnoresExpressions', () => {
		expect(literalsIn('<p>Spremi</p>')).toEqual(['1: Spremi']);
		expect(literalsIn('<button title="Zatvori">{t("x")}</button>')).toEqual(['1: title="Zatvori"']);
		expect(literalsIn('<p>{t("a")} · {n}</p>')).toEqual([]);
		expect(literalsIn('{#if a > b}<span>{t("a", { x: "{y}" })}</span>{/if}')).toEqual([]);
		expect(literalsIn('<script>const x = "<p>Tekst</p>";</script><p>{x}</p>')).toEqual([]);
		expect(literalsIn('<!-- <p>komentar</p> --><i aria-label={t("a")}></i>')).toEqual([]);
		expect(literalsIn('<input placeholder="npr. app" />')).toEqual(['1: placeholder="npr. app"']);
		expect(literalsIn('<p>\n\t(LDAP)\n</p>')).toEqual(['2: (LDAP)']);
		// putanje i datoteke nisu tekst; riječ uz njih jest
		expect(literalsIn('<b title="services/x/compose.yml">_data &nbsp;.env</b>')).toEqual([]);
		expect(literalsIn('<b>datoteka services/x/.env</b>')).toEqual(['1: datoteka services/x/.env']);
	});
});
