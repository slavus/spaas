// Podaci stranice kataloga: catalog/index.yml + templates/<id>/template.yml (jedini izvor; ne prepisuje se ručno).
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { parse } from 'yaml';

/**
 * Direktorij catalog/ repozitorija: traži se od radnog direktorija prema gore (import.meta.url pri `astro build`
 * pokazuje na izgrađeni chunk, ne na izvor).
 */
function catalogRoot(dir = process.cwd()) {
	for (let d = dir; ; d = dirname(d)) {
		if (existsSync(join(d, 'catalog/index.yml'))) return join(d, 'catalog');
		if (dirname(d) === d) throw new Error(`nema catalog/index.yml iznad ${dir}`);
	}
}

/**
 * Sažetak notes: prva rečenica, i sljedeće dok ukupno ostaje ≤ 200 znakova (≤ 300 ako je prva kraća od 60). Granica rečenice je . ! ? iza kojeg
 * slijedi razmak i veliko slovo (pa admin@admin.com ili .env ne lome rečenicu). Bez notes: prazan niz.
 */
export function summarize(notes = '') {
	const sentences = notes.replace(/\s+/g, ' ').trim().split(/(?<=[.!?])\s+(?=[A-Z])/).filter(Boolean);
	let out = sentences.shift() ?? '';
	for (const s of sentences) {
		if (out.length + 1 + s.length > (out.length < 60 ? 300 : 200)) break;
		out += ' ' + s;
	}
	return out;
}

/** Unosi kataloga obogaćeni podacima iz template.yml, redom kao u index.yml. */
export function loadCatalog() {
	const root = catalogRoot();
	const index = parse(readFileSync(join(root, 'index.yml'), 'utf8'));
	return index.entries.map((e) => {
		const t = parse(readFileSync(join(root, e.path, 'template.yml'), 'utf8'));
		return {
			id: e.id,
			version: String(e.version),
			status: e.status,
			license: e.license,
			source: e.source,
			homepage: e.homepage,
			name: t.name,
			description: t.description,
			minMemoryMb: t.minMemoryMb,
			summary: summarize(t.notes),
		};
	});
}
