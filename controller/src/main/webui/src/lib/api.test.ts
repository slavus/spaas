import { afterEach, describe, expect, it, vi } from 'vitest';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { api, ConflictError, describe: describeError, UnauthorizedError, ValidationError, ApiError } = await import(
	'./api'
);

function respond(status: number, body: unknown) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async () => new Response(body === null ? null : JSON.stringify(body), { status }))
	);
}

const saveReq = { spec: { name: 'demo', node: 'edge' }, compose: '', env: null, message: 'm', apply: true, expectedHead: 'a' };

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

describe('api', () => {
	it('409 postaje ConflictError s currentHead', async () => {
		respond(409, { error: 'HEAD se pomaknuo', currentHead: 'abc1234' });
		const err = await api.save('demo', saveReq).catch((e) => e);
		expect(err).toBeInstanceOf(ConflictError);
		expect(err.status).toBe(409);
		expect(err.currentHead).toBe('abc1234');
		expect(err.busy).toBe(false);
	});

	it('409 NODE_BUSY je zauzeće (ne pomaknuti HEAD) s porukom kontrolera', async () => {
		respond(409, { code: 'NODE_BUSY', error: 'Na nodeu edge već radi: restart noda', holder: 'restart noda' });
		const err = await api.save('demo', saveReq).catch((e) => e);
		expect(err).toBeInstanceOf(ConflictError);
		expect(err.busy).toBe(true);
		expect(describeError(err)).toContain('restart noda');
	});

	it('422 postaje ValidationError s popisom kršenja', async () => {
		const violations = [{ code: 'PUBLIC_PORT', container: 'web', message: 'Objavljeni port nije dopušten: 8080:80' }];
		respond(422, { violations });
		const err = await api.save('demo', saveReq).catch((e) => e);
		expect(err).toBeInstanceOf(ValidationError);
		expect(err.violations).toEqual(violations);
	});

	it('422 s porukom bez kršenja daje praznu listu i poruku', async () => {
		respond(422, { error: 'Neispravno ime servisa' });
		const err = await api.importCompose('X', 'services: {}').catch((e) => e);
		expect(err).toBeInstanceOf(ValidationError);
		expect(err.violations).toEqual([]);
		expect(err.message).toBe('Neispravno ime servisa');
	});

	it('401 preusmjerava na prijavu, osim same prijave', async () => {
		respond(401, { error: 'Prijava je obavezna' });
		await expect(api.services()).rejects.toBeInstanceOf(UnauthorizedError);
		expect(goto).toHaveBeenCalledWith('/login');

		goto.mockReset();
		respond(401, { error: 'Neispravno korisničko ime ili lozinka' });
		await expect(api.login('a', 'b')).rejects.toBeInstanceOf(UnauthorizedError);
		expect(goto).not.toHaveBeenCalled();
	});

	it('describe: nedostupan kontroler i 5xx daju hrvatsku poruku', () => {
		expect(describeError(new TypeError('Failed to fetch'))).toBe('Kontroler nije dostupan.');
		expect(describeError(new ApiError(500, 'Internal Server Error'))).toBe('Greška: Internal Server Error');
	});
});
