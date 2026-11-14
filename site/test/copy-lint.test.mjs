import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { BANNED, defaultInputs, lintFiles, lintText } from '../scripts/copy-lint.mjs';

const bad = readFileSync(new URL('fixtures/copy-bad.md', import.meta.url), 'utf8');

test('copyLint catches every banned phrase', () => {
	const found = lintText(bad)
		.filter((p) => p.rule === 'banned-phrase')
		.map((p) => p.match.toLowerCase().replace('’', "'"));
	for (const phrase of BANNED) assert.ok(found.includes(phrase.toLowerCase()), `nije uhvaćeno: ${phrase}`);
	assert.equal(found.filter((f) => f === "it's not just").length, 2); // i s tipografskim apostrofom
});

test('copyLint catches emoji but allows ©', () => {
	const emoji = lintText(bad).filter((p) => p.rule === 'emoji');
	assert.deepEqual(emoji.map((p) => p.match), ['🚀', '✨']);
});

test('copyLint catches a second em dash in a paragraph', () => {
	const dashes = lintText(bad).filter((p) => p.rule === 'em-dash');
	assert.deepEqual(dashes.map((p) => p.line), [15]);
});

test('copyLint ignores code blocks and inline code', () => {
	assert.deepEqual(lintText('```\nrobust 🚀 — —\n```\n\nUse `robust` here.'), []);
});

test('copyLint passes on real content', () => {
	const repo = fileURLToPath(new URL('../../', import.meta.url));
	const files = defaultInputs(repo);
	assert.ok(files.some((f) => f.endsWith('README.md')));
	assert.ok(files.some((f) => f.includes('docs/guide/')));
	assert.ok(files.some((f) => f.includes('site/src/')));
	assert.deepEqual(lintFiles(files, repo), []);
});
