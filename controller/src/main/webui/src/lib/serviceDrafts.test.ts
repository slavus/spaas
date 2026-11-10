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
		expect(after.envRows).toEqual([
			{ key: 'A', value: '2', secret: false, existing: true, hidden: false, comment: null }
		]);
	});

	it('spremanje compose kartice čuva nespremljene .env retke', () => {
		const loaded = detail('a: 1\n', [{ key: 'A', value: '1', secret: false }]);
		const drafts = initialDrafts(loaded);
		drafts.compose = 'a: 2\n';
		drafts.envRows.push({ key: 'NOVI', value: 'x', secret: false, existing: false, hidden: false, comment: null });
		drafts.envMessage = 'env poruka';
		drafts.envFooter = '# moj kraj';

		const after = afterSave(drafts, { ...loaded, compose: 'a: 2\n' }, 'compose');

		expect(after.compose).toBe('a: 2\n');
		expect(after.envRows).toHaveLength(2);
		expect(after.envMessage).toBe('env poruka');
		expect(after.envFooter).toBe('# moj kraj');
	});

	it('initialDrafts uzima komentare na kraju .env-a', () => {
		expect(initialDrafts({ ...detail('', []), envFooter: '# kraj' }).envFooter).toBe('# kraj');
		expect(initialDrafts(detail('', [])).envFooter).toBeNull();
	});

	it('envForSave: prazna skrivena tajna je null, oznaka tajne je ručna, komentar ide uz varijablu', () => {
		const base = { existing: true, hidden: false, comment: null };
		const rows: EnvRow[] = [
			{ ...base, key: 'DB_PASSWORD', value: '', secret: true, hidden: true },
			{ ...base, key: 'OLD_TOKEN', value: '', secret: true, hidden: true, cleared: true },
			{ ...base, key: 'API_TOKEN', value: 'nova', secret: true, hidden: true },
			{ ...base, key: 'HOST', value: '', secret: false, comment: '# domaćin' },
			{ ...base, key: 'KEYCLOAK_HOSTNAME', value: 'auth', secret: false, existing: false },
			{ ...base, key: 'SMTP_LOGIN', value: 'ana', secret: true, existing: false },
			{ ...base, key: ' PORT ', value: '80', secret: false, existing: false },
			{ ...base, key: '  ', value: 'ignoriran', secret: false, existing: false }
		];
		expect(envForSave(rows)).toEqual([
			{ key: 'DB_PASSWORD', value: null, secret: true, comment: null },
			// „isprazni“: izričito prazna vrijednost, ne zadržavanje stare
			{ key: 'OLD_TOKEN', value: '', secret: true, comment: null },
			{ key: 'API_TOKEN', value: 'nova', secret: true, comment: null },
			{ key: 'HOST', value: '', secret: false, comment: '# domaćin' },
			{ key: 'KEYCLOAK_HOSTNAME', value: 'auth', secret: false, comment: null },
			{ key: 'SMTP_LOGIN', value: 'ana', secret: true, comment: null },
			{ key: 'PORT', value: '80', secret: false, comment: null }
		]);
	});
});
