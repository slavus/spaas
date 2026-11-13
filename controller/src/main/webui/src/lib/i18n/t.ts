import { catalog, locale, localeOf, type Tree } from './locale.svelte.ts';
import type { Lang } from './languages.ts';

const chains = new Map<Lang, readonly Lang[]>();

/** Jezici kojima se traži tekst: izabrani, zatim engleski, zatim hrvatski (izvorni katalog). */
function chain(lang: Lang): readonly Lang[] {
	let c = chains.get(lang);
	if (!c) {
		c = [...new Set<Lang>([lang, 'en', 'hr'])];
		chains.set(lang, c);
	}
	return c;
}

function lookupIn(tree: Tree | undefined, key: string): string | undefined {
	let node: string | Tree | undefined = tree;
	for (const part of key.split('.')) {
		node = typeof node === 'object' ? node[part] : undefined;
	}
	return typeof node === 'string' ? node : undefined;
}

function fill(text: string, params?: Record<string, string | number>): string {
	if (!params) return text;
	return text.replace(/\{(\w+)\}/g, (m, name: string) => (name in params ? String(params[name]) : m));
}

/**
 * Prijevod za ključ s točkama (npr. `greska.konflikt`) na trenutnom jeziku (`locale.lang`), uz zamjenu engleskim pa
 * hrvatskim; bez prijevoda vraća sam ključ. `{ime}` u tekstu zamjenjuje se vrijednošću iz `params`.
 */
export function t(key: string, params?: Record<string, string | number>): string {
	for (const lang of chain(locale.lang)) {
		const text = lookupIn(catalog(lang), key);
		if (text !== undefined) return fill(text, params);
	}
	return key;
}

const rules = new Map<Lang, Intl.PluralRules>();

function plural(lang: Lang): Intl.PluralRules {
	let r = rules.get(lang);
	if (!r) {
		r = new Intl.PluralRules(localeOf(lang));
		rules.set(lang, r);
	}
	return r;
}

/**
 * Prijevod s brojem `n` (u tekstu `{n}`): oblik `<ključ>_<kategorija>` prema CLDR pravilima jezika
 * (`Intl.PluralRules`: `zero`, `one`, `two`, `few`, `many`), a bez takvog ključa sam `<ključ>` (i za `other`).
 * Kad jezik nema ključ, tekst i oblik dolaze iz zamjenskog jezika, po njegovim pravilima.
 */
export function tn(key: string, n: number, params?: Record<string, string | number>): string {
	for (const lang of chain(locale.lang)) {
		const tree = catalog(lang);
		const text = lookupIn(tree, `${key}_${plural(lang).select(n)}`) ?? lookupIn(tree, key);
		if (text !== undefined) return fill(text, { ...params, n });
	}
	return key;
}
