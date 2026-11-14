// Verzija uputa u podnožju: na tagu v* u CI-ju (plitki checkout bez tagova) dolazi iz GITHUB_REF_NAME.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { resolveVersion } from '../scripts/write-version.mjs';

const noGit = () => {
	throw new Error('nema tagova');
};

test('tagBuildInCiUsesRefName', () => {
	assert.equal(resolveVersion({ GITHUB_REF_TYPE: 'tag', GITHUB_REF_NAME: 'v1.4.0' }, noGit), 'v1.4.0');
});

test('branchBuildFallsBackToGitDescribeOrDev', () => {
	assert.equal(resolveVersion({ GITHUB_REF_TYPE: 'branch', GITHUB_REF_NAME: 'main' }, () => 'v1.3.0'), 'v1.3.0');
	assert.equal(resolveVersion({}, noGit), 'dev');
	assert.equal(resolveVersion({}, () => ''), 'dev');
});

test('nonVersionTagIsIgnored', () => {
	assert.equal(resolveVersion({ GITHUB_REF_TYPE: 'tag', GITHUB_REF_NAME: 'x"; alert(1)' }, noGit), 'dev');
});
