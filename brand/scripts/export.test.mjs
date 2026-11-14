// Provjere izvezenih logotipa i ikona (node --test). Pokreni `npm run export` prije testova.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const brand = join(dirname(fileURLToPath(import.meta.url)), '..');
const PALETTE = ['#dde1e5', '#fbfcfd', '#1b232d', '#66717e', '#c9cfd6', '#ff5b1f', '#1f9d6b', '#d63c3c',
  '#e8a13a', '#16202b', '#2c3b4c', '#d5dee7', '#7d8fa3', '#e8ebee'];
const LOGOS = ['mark', 'mark-dark', 'mark-mono-black', 'mark-mono-white', 'horizontal', 'horizontal-dark',
  'stacked', 'stacked-dark'];
const svgs = () => [...LOGOS.map((n) => join(brand, 'logo', `${n}.svg`)), join(brand, 'favicon', 'favicon.svg')];

function pngSize(file) {
  const b = readFileSync(file);
  assert.equal(b.toString('latin1', 1, 4), 'PNG', `${file} nije PNG`);
  return [b.readUInt32BE(16), b.readUInt32BE(20)];
}

test('exportsAllSizes', () => {
  for (const s of [16, 32, 48, 180, 192, 512]) {
    const f = join(brand, 'export', 'png', `icon-${s}.png`);
    assert.ok(existsSync(f), `nema ${f}`);
    assert.deepEqual(pngSize(f), [s, s]);
  }
  const ico = readFileSync(join(brand, 'export', 'favicon.ico'));
  assert.equal(ico.readUInt16LE(2), 1, 'ICO tip');
  assert.deepEqual([...Array(ico.readUInt16LE(4)).keys()].map((i) => ico[6 + i * 16] || 256), [16, 32, 48]);
});

test('svgsHaveTitleAndViewBox', () => {
  for (const f of svgs()) {
    const s = readFileSync(f, 'utf8');
    assert.match(s, /<svg[^>]*\sviewBox="[\d. ]+"/, f);
    assert.match(s, /<title>[^<]+<\/title>/, f);
  }
});

test('onlyPaletteColors', () => {
  for (const f of svgs()) {
    const s = readFileSync(f, 'utf8');
    const colors = [...s.matchAll(/(?:fill|stroke)(?:="|:\s*)([^";]+)/g)].map((m) => m[1].trim().toLowerCase());
    assert.ok(colors.length > 0, f);
    for (const c of colors) assert.ok(c === 'none' || PALETTE.includes(c), `${f}: ${c}`);
    assert.doesNotMatch(s, /Gradient|filter|opacity/i, f);
  }
});

test('noTextElements', () => {
  for (const f of svgs()) assert.doesNotMatch(readFileSync(f, 'utf8'), /<text|<tspan|font-family/, f);
  for (const n of ['horizontal', 'horizontal-dark', 'stacked', 'stacked-dark'])
    assert.ok((readFileSync(join(brand, 'logo', `${n}.svg`), 'utf8').match(/<path/g) ?? []).length >= 2, n);
});

test('previewGenerated', () => {
  assert.ok(readdirSync(brand).includes('preview.html'));
  assert.deepEqual(pngSize(join(brand, 'preview.png')).every((x) => x > 0), true);
});
