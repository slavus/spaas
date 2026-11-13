import hr from './hr.json';
import { browserLang, isLang, language, pickLang, type Lang } from './languages.ts';

export type Tree = { [key: string]: string | Tree };

/** Trenutni jezik sučelja; `t` i formateri ga čitaju, pa se predlošci osvježe kad se promijeni. */
export const locale = $state({ lang: 'hr' as Lang });

/** Učitani katalozi; hrvatski je uvijek tu (zadnja zamjena), ostali se učitavaju lijeno. */
let catalogs = $state.raw<Partial<Record<Lang, Tree>>>({ hr: hr as Tree });

/** Vite chunk po jeziku: katalog se preuzima tek kad zatreba. */
const loaders = import.meta.glob<Tree>(['./*.json', '!./hr.json'], { import: 'default' });

export const STORAGE_KEY = 'spaas-lang';

export function catalog(lang: Lang): Tree | undefined {
	return catalogs[lang];
}

/** Dodaje (ili zamjenjuje) katalog jezika; za testove i kataloge učitane drugim putem. */
export function addCatalog(lang: Lang, tree: Tree): void {
	catalogs = { ...catalogs, [lang]: tree };
}

export function localeOf(lang: Lang): string {
	return language(lang).locale;
}

async function load(lang: Lang): Promise<void> {
	if (catalogs[lang]) return;
	const loader = loaders[`./${lang}.json`];
	if (!loader) return; // jezik još nema katalog: tekst dolazi iz engleskog ili hrvatskog
	try {
		addCatalog(lang, await loader());
	} catch {
		// katalog se nije preuzeo (mreža): do sljedećeg pokušaja zamjenski jezik
	}
}

let seq = 0;

/**
 * Mijenja jezik sučelja: učita katalog jezika (i engleski kao prvu zamjenu), postavi `lang` i `dir` na `<html>` i
 * zapamti izbor u ovom pregledniku (`remember: false` za jezik koji nitko nije birao, npr. jezik preglednika). Kod
 * brzih uzastopnih poziva vrijedi zadnji.
 */
export async function setLang(lang: Lang, remember = true): Promise<void> {
	const mine = ++seq;
	await Promise.all([load(lang), lang === 'hr' ? undefined : load('en')]);
	if (mine !== seq) return;
	locale.lang = lang;
	if (typeof document !== 'undefined') {
		document.documentElement.lang = lang;
		document.documentElement.dir = language(lang).dir;
	}
	if (!remember) return;
	try {
		localStorage.setItem(STORAGE_KEY, lang);
	} catch {
		// bez spremišta (privatni način): izbor vrijedi do osvježavanja
	}
}

function browserLangs(): readonly string[] {
	if (typeof navigator === 'undefined') return [];
	return navigator.languages?.length ? navigator.languages : navigator.language ? [navigator.language] : [];
}

/**
 * Jezik pri pokretanju (`pickLang`): izbor korisnika, zadnji izbor u pregledniku, jezik preglednika, zadani jezik
 * klastera, `hr`. Zadani jezik klastera (`cluster`, npr. `GET /api/public`) traži se samo kad ništa prije ne odgovara;
 * greška znači `hr`. Pamti se samo jezik koji je netko izabrao (korisnik ili ovaj preglednik).
 */
export async function initLang(user: string | null | undefined, cluster: () => Promise<string | null>): Promise<void> {
	const stored = storedLang();
	const browser = browserLangs();
	const chosen = isLang(user) || isLang(stored);
	let def: string | null = null;
	if (!chosen && !browserLang(browser)) {
		try {
			def = await cluster();
		} catch {
			// bez zadanog jezika klastera: hr
		}
	}
	await setLang(pickLang(user, stored, browser, def), chosen);
}

/** Zadnji izbor jezika u ovom pregledniku (za prijavu); null bez njega ili bez spremišta. */
export function storedLang(): string | null {
	try {
		return localStorage.getItem(STORAGE_KEY);
	} catch {
		return null;
	}
}
