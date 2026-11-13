import { describe, expect, it } from 'vitest';

/** Svi stilovi GUI-ja kao tekst (Vite `?raw`): komponente i zajednički CSS. */
const sources = import.meta.glob<string>(['/src/**/*.svelte', '/src/**/*.css'], {
	query: '?raw',
	import: 'default',
	eager: true
});

/** Fizička svojstva koja se u arapskom (RTL) ne zrcale; umjesto njih idu logička (`margin-inline-start`…). */
const PHYSICAL =
	/(?:^|[\s;{])(?:margin-(?:left|right)|padding-(?:left|right)|border-(?:left|right)(?:-[a-z]+)?|left|right)\s*:|text-align\s*:\s*(?:left|right)\b/;

/** `margin`/`padding` s četiri vrijednosti i različitim lijevim i desnim rubom (`margin-inline: a b` zrcali). */
function asymmetricShorthand(line: string): boolean {
	const m = /(?:^|[\s;{])(?:margin|padding)\s*:\s*([^;{}]+);/.exec(line);
	const v = m?.[1].trim().split(/\s+/) ?? [];
	return v.length === 4 && v[1] !== v[3];
}

describe('rtl', () => {
	it('noPhysicalProperties', () => {
		const files = Object.keys(sources);
		expect(files.length).toBeGreaterThan(50);
		const found: string[] = [];
		for (const [file, text] of Object.entries(sources)) {
			// samo stilovi: CSS datoteke i blok <style> komponente
			const style = file.endsWith('.css') ? text : (/<style[^>]*>([\s\S]*?)<\/style>/.exec(text)?.[1] ?? '');
			const offset = file.endsWith('.css') ? 0 : text.slice(0, text.indexOf(style)).split('\n').length - 1;
			style.split('\n').forEach((line, i) => {
				if ((PHYSICAL.test(line) || asymmetricShorthand(line)) && !line.includes('rtl-ok')) found.push(`${file}:${offset + i + 1}: ${line.trim()}`);
			});
		}
		expect(found).toEqual([]);
	});

	it('patternCatchesPhysical', () => {
		for (const bad of ['margin-left: 4px;', '\tright: 0;', 'border-right: 1px solid', 'text-align: right;', '{left:0}']) {
			expect(PHYSICAL.test(bad), bad).toBe(true);
		}
		for (const ok of ['margin-inline-start: 4px;', 'inset-inline-end: 0;', 'text-align: start;', 'align-items: left-ish']) {
			expect(PHYSICAL.test(ok), ok).toBe(false);
		}
		expect(asymmetricShorthand('\tpadding: 4px 28px 4px 9px;')).toBe(true);
		expect(asymmetricShorthand('\tmargin: 0 0 0 18px;')).toBe(true);
		expect(asymmetricShorthand('\tmargin: 4px 8px 2px 8px;')).toBe(false);
		expect(asymmetricShorthand('\tpadding: 6px 14px;')).toBe(false);
	});
});
