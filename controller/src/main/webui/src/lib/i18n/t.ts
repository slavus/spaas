import hr from './hr.json';

type Tree = { [key: string]: string | Tree };

const messages: Tree = hr;

/**
 * Prijevod za ključ s točkama (npr. `greska.konflikt`); bez prijevoda vraća sam ključ.
 * `{ime}` u tekstu zamjenjuje se vrijednošću iz `params`.
 */
export function t(key: string, params?: Record<string, string | number>): string {
	const node = lookup(key);
	if (node === undefined) {
		return key;
	}
	if (!params) {
		return node;
	}
	return node.replace(/\{(\w+)\}/g, (m, name: string) => (name in params ? String(params[name]) : m));
}

function lookup(key: string): string | undefined {
	let node: string | Tree | undefined = messages;
	for (const part of key.split('.')) {
		node = typeof node === 'object' ? node[part] : undefined;
	}
	return typeof node === 'string' ? node : undefined;
}

/**
 * Prijevod s brojem `n` (u tekstu `{n}`) u hrvatskom obliku: `<ključ>_jedan` za 1, 21, 31… (ne 11),
 * `<ključ>_nekoliko` za 2–4, 22–24… (ne 12–14), inače sam `<ključ>`. Oblik koji ne postoji pada na `<ključ>`.
 */
export function tn(key: string, n: number, params?: Record<string, string | number>): string {
	const mod10 = n % 10;
	const mod100 = n % 100;
	const form =
		mod10 === 1 && mod100 !== 11
			? '_jedan'
			: mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)
				? '_nekoliko'
				: '';
	const chosen = form && lookup(key + form) !== undefined ? key + form : key;
	return t(chosen, { ...params, n });
}
