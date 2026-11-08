import { describe, expect, it } from 'vitest';
import type { ServiceDetail } from './api';
import { afterSave, envForSave, initialDrafts, type EnvRow } from './serviceDrafts';

const detail = (compose: string, env: ServiceDetail['env']): ServiceDetail => ({
	spec: { name: 'demo', node: 'edge' },
	compose,
	env,
	head: 'abc1234'
});

describe('serviceDrafts', () => {
	it('spremanje .env kartice čuva nespremljeni compose nacrt', () => {
		const loaded = detail('image: nginx:1.27\n', [{ key: 'A', value: '1', secret: false }]);
		let drafts = initialDrafts(loaded);
		drafts = { ...drafts, compose: 'image: nginx:1.29\n', composeMessage: 'moja poruka' };
		drafts.envRows[0].value = '2';

		const fresh = { ...loaded, env: [{ key: 'A', value: '2', secret: false }], head: 'def5678' };
		const after = afterSave(drafts, fresh, 'env');

		expect(after.compose).toBe('image: nginx:1.29\n');
		expect(after.composeMessage).toBe('moja poruka');
		expect(after.envRows).toEqual([{ key: 'A', value: '2', secret: false, existing: true }]);
	});

	it('spremanje compose kartice čuva nespremljene .env retke', () => {
		const loaded = detail('a: 1\n', [{ key: 'A', value: '1', secret: false }]);
		const drafts = initialDrafts(loaded);
		drafts.compose = 'a: 2\n';
		drafts.envRows.push({ key: 'NOVI', value: 'x', secret: false, existing: false });
		drafts.envMessage = 'env poruka';

		const after = afterSave(drafts, { ...loaded, compose: 'a: 2\n' }, 'compose');

		expect(after.compose).toBe('a: 2\n');
		expect(after.envRows).toHaveLength(2);
		expect(after.envMessage).toBe('env poruka');
	});

	it('envForSave: prazna postojeća tajna je null, nov ključ s PASS/SECRET/KEY/TOKEN je tajna', () => {
		const rows: EnvRow[] = [
			{ key: 'DB_PASSWORD', value: '', secret: true, existing: true },
			{ key: 'API_TOKEN', value: 'nova', secret: true, existing: true },
			{ key: 'HOST', value: '', secret: false, existing: true },
			{ key: 'my_secret', value: 's', secret: false, existing: false },
			{ key: 'PASSPHRASE', value: 'p', secret: false, existing: false },
			{ key: 'SSH_KEY', value: 'k', secret: false, existing: false },
			{ key: 'GH_TOKEN', value: 't', secret: false, existing: false },
			{ key: ' PORT ', value: '80', secret: false, existing: false },
			{ key: '  ', value: 'ignoriran', secret: false, existing: false }
		];
		expect(envForSave(rows)).toEqual([
			{ key: 'DB_PASSWORD', value: null, secret: true },
			{ key: 'API_TOKEN', value: 'nova', secret: true },
			{ key: 'HOST', value: '', secret: false },
			{ key: 'my_secret', value: 's', secret: true },
			{ key: 'PASSPHRASE', value: 'p', secret: true },
			{ key: 'SSH_KEY', value: 'k', secret: true },
			{ key: 'GH_TOKEN', value: 't', secret: true },
			{ key: 'PORT', value: '80', secret: false }
		]);
	});
});
