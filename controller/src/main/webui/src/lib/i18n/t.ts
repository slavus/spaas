import hr from './hr.json';

type Tree = { [key: string]: string | Tree };

const messages: Tree = hr;

/**
 * Prijevod za ključ s točkama (npr. `greska.konflikt`); bez prijevoda vraća sam ključ.
 * `{ime}` u tekstu zamjenjuje se vrijednošću iz `params`.
 */
export function t(key: string, params?: Record<string, string | number>): string {
	let node: string | Tree | undefined = messages;
	for (const part of key.split('.')) {
		node = typeof node === 'object' ? node[part] : undefined;
	}
	if (typeof node !== 'string') {
		return key;
	}
	if (!params) {
		return node;
	}
	return node.replace(/\{(\w+)\}/g, (m, name: string) => (name in params ? String(params[name]) : m));
}
