import { describe, expect, it } from 'vitest';
import { LANGUAGES, type Lang } from './languages.ts';
import type { Tree } from './locale.svelte.ts';

/** Svi katalozi u repou (`<jezik>.json`). */
const files = import.meta.glob<Tree>('./*.json', { import: 'default', eager: true });
const catalogs = Object.fromEntries(
	Object.entries(files).map(([path, tree]) => [path.replace(/^\.\/|\.json$/g, ''), tree])
) as Partial<Record<Lang, Tree>>;

/** CLDR kategorije množine osim `other` (osnovni ključ bez sufiksa). */
const PLURAL = /_(zero|one|two|few|many)$/;

/** Ravni popis `ključ → tekst` (ključevi s točkama). */
function flatten(tree: Tree, prefix = ''): Map<string, string> {
	const out = new Map<string, string>();
	for (const [k, v] of Object.entries(tree)) {
		if (typeof v === 'string') out.set(prefix + k, v);
		else for (const [kk, vv] of flatten(v, `${prefix}${k}.`)) out.set(kk, vv);
	}
	return out;
}

const flat = Object.fromEntries(Object.entries(catalogs).map(([l, t]) => [l, flatten(t!)])) as Partial<
	Record<Lang, Map<string, string>>
>;
const hr = flat.hr!;
const en = flat.en ?? new Map<string, string>();

/** Ključevi bez oblika množine (osnovni ključ je `other`). */
const baseKeys = (m: Map<string, string>) => new Set([...m.keys()].filter((k) => !PLURAL.test(k)));

/** Osnovni ključevi s oblicima množine (u izvornom hrvatskom katalogu). */
const pluralBases = new Set([...hr.keys()].filter((k) => PLURAL.test(k)).map((k) => k.replace(PLURAL, '')));

/** `{ime}` u tekstu, kao skup (redoslijed se u prijevodu smije promijeniti). */
const placeholders = (s: string) => [...new Set(s.match(/\{[^{}]*\}/g) ?? [])].sort();

/** Tehnički pojmovi koji se ne prevode: gdje su u engleskom, moraju biti i u prijevodu. */
const TERMS = ['Compose', 'LDAP', 'WireGuard', 'Caddy', 'TOTP', 'MFA', 'Swarm', 'SSH', 'YAML', 'restic'];

describe('catalog', () => {
	it('hrAndEnExist', () => {
		expect(Object.keys(catalogs).sort()).toEqual(expect.arrayContaining(['en', 'hr']));
		// samo jezici sučelja
		for (const lang of Object.keys(catalogs)) expect(LANGUAGES.map((l) => l.code)).toContain(lang);
	});

	describe.each(LANGUAGES.map((l) => [l.code, l.locale] as const))('%s', (lang, locale) => {
		const cat = () => {
			const m = flat[lang];
			if (!m) throw new Error(`nema kataloga src/lib/i18n/${lang}.json`);
			return m;
		};

		it('allLanguagesSameKeys', () => {
			const keys = baseKeys(cat());
			const want = baseKeys(hr);
			expect([...want].filter((k) => !keys.has(k)), 'nedostaje').toEqual([]);
			expect([...keys].filter((k) => !want.has(k)), 'višak').toEqual([]);
		});

		it('placeholdersMatch', () => {
			const ref = lang === 'en' ? hr : en;
			const bad: string[] = [];
			for (const [k, v] of cat()) {
				const base = k.replace(PLURAL, '');
				const want = ref.get(base);
				if (want === undefined) continue;
				const got = placeholders(v);
				const exp = placeholders(want);
				// oblik množine smije izostaviti broj ({n}), npr. arapski „dvije“ ili „jedan“
				const ok = PLURAL.test(k)
					? got.every((p) => exp.includes(p)) && exp.every((p) => p === '{n}' || got.includes(p))
					: JSON.stringify(got) === JSON.stringify(exp);
				if (!ok) bad.push(`${k}: ${got.join(' ')} ≠ ${exp.join(' ')}`);
			}
			expect(bad).toEqual([]);
		});

		it('pluralFormsComplete', () => {
			const cats: string[] = new Intl.PluralRules(locale).resolvedOptions().pluralCategories.filter((c) => c !== 'other');
			const m = cat();
			const missing: string[] = [];
			for (const base of pluralBases) for (const c of cats) if (!m.has(`${base}_${c}`)) missing.push(`${base}_${c}`);
			const extra = [...m.keys()].filter((k) => {
				const c = PLURAL.exec(k)?.[1];
				return c !== undefined && (!cats.includes(c) || !pluralBases.has(k.replace(PLURAL, '')));
			});
			expect(missing, 'nedostaju oblici').toEqual([]);
			expect(extra, 'oblici kojih jezik nema').toEqual([]);
		});

		it('noEmptyStrings', () => {
			expect([...cat()].filter(([, v]) => !v.trim()).map(([k]) => k)).toEqual([]);
		});

		it('technicalTermsKept', () => {
			if (lang === 'hr' || lang === 'en') return;
			const bad: string[] = [];
			for (const [k, v] of en) {
				const got = cat().get(k);
				if (got === undefined) continue;
				for (const term of TERMS) if (v.includes(term) && !got.includes(term)) bad.push(`${k}: ${term}`);
			}
			expect(bad).toEqual([]);
		});
	});
});
