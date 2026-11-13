import { afterEach, describe, expect, it } from 'vitest';
import { LANGUAGES, pickLang } from './languages.ts';
import { addCatalog, locale, localeOf, setLang } from './locale.svelte.ts';
import { t, tn } from './t.ts';
import hr from './hr.json';
import { ago, bytes, day, num, pct } from '#lib/format.ts';

/** Intl stavlja tvrde i uske razmake; testovi ih čitaju kao obične. */
const sp = (s: string) => s.replace(/[  ]/g, ' ');

afterEach(() => {
	locale.lang = 'hr';
});

describe('i18n', () => {
	it('languagesMatchServer', () => {
		// isti redoslijed kao Languages.SUPPORTED na poslužitelju
		expect(LANGUAGES.map((l) => l.code)).toEqual(['hr', 'en', 'zh', 'hi', 'es', 'fr', 'ar', 'pt', 'ru', 'de', 'ja', 'it']);
		expect(LANGUAGES.filter((l) => !l.beta).map((l) => l.code)).toEqual(['hr', 'en']);
		expect(LANGUAGES.filter((l) => l.dir === 'rtl').map((l) => l.code)).toEqual(['ar']);
		expect(localeOf('ar')).toBe('ar-u-nu-latn');
		expect(localeOf('en')).toBe('en-GB');
	});

	it('fallsBackToEnglishThenCroatian', () => {
		addCatalog('en', { test: { obaJezika: 'both (en)', samoEn: 'only en' } });
		addCatalog('de', { test: { obaJezika: 'beide (de)' } });
		locale.lang = 'de';
		expect(t('test.obaJezika')).toBe('beide (de)');
		expect(t('test.samoEn')).toBe('only en');
		// ključ samo u hr.json
		expect(t('greska.ponovi')).toBe((hr as { greska: { ponovi: string } }).greska.ponovi);
		expect(t('nema.takvog.kljuca')).toBe('nema.takvog.kljuca');
		// parametri i u zamjenskom jeziku
		addCatalog('en', { test: { obaJezika: 'both (en)', samoEn: 'only en', s: 'hi {ime}' } });
		expect(t('test.s', { ime: 'Ana' })).toBe('hi Ana');
	});

	it('pluralUsesIntlCategories', () => {
		addCatalog('ru', { p: { x: 'other {n}', x_one: 'one {n}', x_few: 'few {n}', x_many: 'many {n}' } });
		locale.lang = 'ru';
		expect([1, 2, 5, 21].map((n) => tn('p.x', n))).toEqual(['one 1', 'few 2', 'many 5', 'one 21']);

		addCatalog('ar', {
			p: { x: 'other {n}', x_zero: 'zero {n}', x_one: 'one {n}', x_two: 'two {n}', x_few: 'few {n}', x_many: 'many {n}' }
		});
		locale.lang = 'ar';
		expect([0, 1, 2, 3, 11, 100].map((n) => tn('p.x', n))).toEqual([
			'zero 0',
			'one 1',
			'two 2',
			'few 3',
			'many 11',
			'other 100'
		]);

		// japanski nema množine: uvijek osnovni ključ
		addCatalog('ja', { p: { x: 'ja {n}', x_one: 'nikad' } });
		locale.lang = 'ja';
		expect(tn('p.x', 5)).toBe('ja 5');
		expect(tn('p.x', 1)).toBe('ja 1');

		// hrvatski kao dosad (1, 2–4, ostalo)
		locale.lang = 'hr';
		expect([1, 2, 5, 11, 21].map((n) => tn('pregled.nadogradnje', n))).toEqual([
			'1 servis ima noviju verziju',
			'2 servisa imaju noviju verziju',
			'5 servisa ima noviju verziju',
			'11 servisa ima noviju verziju',
			'21 servis ima noviju verziju'
		]);

		// oblik iz zamjenskog jezika bira se pravilima tog jezika: ruski korisnik bez prijevoda vidi
		// hrvatski tekst u hrvatskom obliku, ne hrvatski „few“ za ruski broj
		locale.lang = 'ru';
		expect(tn('pregled.nadogradnje', 5)).toBe('5 servisa ima noviju verziju');
		expect(tn('pregled.nadogradnje', 3)).toBe('3 servisa imaju noviju verziju');
	});

	it('noLegacyPluralSuffixes', () => {
		const keys: string[] = [];
		const walk = (o: object, p: string) => {
			for (const [k, v] of Object.entries(o)) {
				if (typeof v === 'object' && v) walk(v, `${p}${k}.`);
				else keys.push(p + k);
			}
		};
		walk(hr, '');
		expect(keys.filter((k) => /_(jedan|nekoliko)$/.test(k))).toEqual([]);
		expect(keys.filter((k) => k.endsWith('_one')).length).toBeGreaterThan(0);
	});

	it('setLangSetsHtmlLangAndDir', async () => {
		await setLang('ar');
		expect(locale.lang).toBe('ar');
		expect(document.documentElement.lang).toBe('ar');
		expect(document.documentElement.dir).toBe('rtl');
		expect(localStorage.getItem('spaas-lang')).toBe('ar');
		await setLang('hr');
		expect(document.documentElement.lang).toBe('hr');
		expect(document.documentElement.dir).toBe('ltr');
		expect(localStorage.getItem('spaas-lang')).toBe('hr');
	});

	it('pickLangOrder', () => {
		// 1. izbor korisnika na poslužitelju
		expect(pickLang('de', 'fr', ['es-ES'], 'it')).toBe('de');
		// 2. zadnji izbor u ovom pregledniku
		expect(pickLang(null, 'fr', ['es-ES'], 'it')).toBe('fr');
		// 3. jezik preglednika, ako je podržan (regija se zanemaruje)
		expect(pickLang(null, null, ['en-US'], 'it')).toBe('en');
		expect(pickLang(null, null, ['sv-SE', 'pt-PT'], 'it')).toBe('pt');
		// 4. zadani jezik klastera
		expect(pickLang(null, null, ['sv-SE'], 'it')).toBe('it');
		// 5. hrvatski
		expect(pickLang(null, null, [], 'xx')).toBe('hr');
		// neispravne vrijednosti se preskaču
		expect(pickLang('xx', 'EN?', ['zz'], 'ja')).toBe('ja');
	});

	it('formatUsesLocale', () => {
		expect(sp(day('2026-11-13'))).toBe('13. 11. 2026.');
		locale.lang = 'en';
		expect(day('2026-11-13')).toBe('13/11/2026');
		locale.lang = 'de';
		expect(day('2026-11-13')).toBe('13.11.2026');
		expect(sp(num(1234.5, 1))).toBe('1.234,5');
		locale.lang = 'ar';
		expect(day('2026-11-13')).toMatch(/13/);
		expect(day('2026-11-13')).not.toMatch(/[٠-٩]/);
		expect(num(1234.5, 1)).not.toMatch(/[٠-٩]/);
		locale.lang = 'en';
		expect(num(1234.5, 1)).toBe('1,234.5');
		expect(pct(0.42)).toBe('0.4%');
		expect(pct(75.4)).toBe('75%');
		expect(bytes(1536 * 1024 * 1024)).toBe('1.5 G');
		locale.lang = 'hr';
		expect(sp(pct(0.42))).toBe('0,4 %');
		expect(sp(bytes(1536 * 1024 * 1024))).toBe('1,5 G');
	});

	it('agoRelative', () => {
		const now = Date.parse('2026-11-13T10:00:00Z');
		const iso = new Date(now - 40_000).toISOString();
		expect(ago(iso, now)).toBe('prije 40 sekundi');
		locale.lang = 'en';
		expect(ago(iso, now)).toBe('40 seconds ago');
		expect(ago(new Date(now - 3 * 3600_000).toISOString(), now)).toBe('3 hours ago');
		expect(ago(new Date(now - 86400_000).toISOString(), now)).toBe('yesterday');
		expect(ago('nije datum', now)).toBe('nije datum');
	});
});
