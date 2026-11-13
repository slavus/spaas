/** Jezici sučelja; isti kodovi i redoslijed kao `Languages.SUPPORTED` na poslužitelju. */
export type Lang = 'hr' | 'en' | 'zh' | 'hi' | 'es' | 'fr' | 'ar' | 'pt' | 'ru' | 'de' | 'ja' | 'it';

export interface Language {
	code: Lang;
	/** izvorni naziv jezika (mockup `LANGS`) */
	name: string;
	/** lokal za `Intl` (datumi, brojevi, množina); arapski s latiničnim znamenkama kao IP adrese i logovi */
	locale: string;
	dir: 'ltr' | 'rtl';
	/** strojni prijevod koji još nije pregledao izvorni govornik */
	beta: boolean;
}

export const LANGUAGES: readonly Language[] = [
	{ code: 'hr', name: 'Hrvatski', locale: 'hr-HR', dir: 'ltr', beta: false },
	{ code: 'en', name: 'English', locale: 'en-GB', dir: 'ltr', beta: false },
	{ code: 'zh', name: '中文', locale: 'zh-CN', dir: 'ltr', beta: true },
	{ code: 'hi', name: 'हिन्दी', locale: 'hi-IN', dir: 'ltr', beta: true },
	{ code: 'es', name: 'Español', locale: 'es-ES', dir: 'ltr', beta: true },
	{ code: 'fr', name: 'Français', locale: 'fr-FR', dir: 'ltr', beta: true },
	{ code: 'ar', name: 'العربية', locale: 'ar-u-nu-latn', dir: 'rtl', beta: true },
	{ code: 'pt', name: 'Português', locale: 'pt-BR', dir: 'ltr', beta: true },
	{ code: 'ru', name: 'Русский', locale: 'ru-RU', dir: 'ltr', beta: true },
	{ code: 'de', name: 'Deutsch', locale: 'de-DE', dir: 'ltr', beta: true },
	{ code: 'ja', name: '日本語', locale: 'ja-JP', dir: 'ltr', beta: true },
	{ code: 'it', name: 'Italiano', locale: 'it-IT', dir: 'ltr', beta: true }
];

/** Upute za ispravke strojnih prijevoda (dokumentacija, Task 14). */
export const TRANSLATIONS_GUIDE = 'https://github.com/slavus/spaas/blob/main/docs/guide/translations.md';

const BY_CODE = new Map<string, Language>(LANGUAGES.map((l) => [l.code, l]));

export function isLang(v: unknown): v is Lang {
	return typeof v === 'string' && BY_CODE.has(v);
}

export function language(lang: Lang): Language {
	return BY_CODE.get(lang) ?? LANGUAGES[0];
}

/**
 * Jezik sučelja, prvi poznati redom: izbor korisnika (poslužitelj) → zadnji izbor u ovom pregledniku → jezik
 * preglednika (bez regije: `en-US` → `en`, `pt-PT` → `pt`) → zadani jezik klastera → `hr`.
 */
export function pickLang(
	user: string | null | undefined,
	stored: string | null | undefined,
	browser: readonly string[],
	cluster: string | null | undefined
): Lang {
	if (isLang(user)) return user;
	if (isLang(stored)) return stored;
	return browserLang(browser) ?? (isLang(cluster) ? cluster : 'hr');
}

/** Prvi podržani jezik preglednika (bez regije); null kad nijedan nije podržan. */
export function browserLang(browser: readonly string[]): Lang | null {
	for (const tag of browser) {
		const base = tag.toLowerCase().split(/[-_]/)[0];
		if (isLang(base)) return base;
	}
	return null;
}
