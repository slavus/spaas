import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { MoveOptions } from '#lib/api.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { default: ServiceMove } = await import('./ServiceMove.svelte');
const { blocking, candidateLabel, downtimeMinutes, gb } = await import('./move');

type Call = { method: string; url: string; body: unknown };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

const OPTIONS: MoveOptions = {
	dataBytes: 4_000_000_000,
	downtimeSeconds: 360,
	note: null,
	problems: [],
	requirements: ['Vjerodajnice za čitanje (secrets/backup-reader.age) moraju moći čitati spaas/app'],
	attention: [],
	candidates: [
		{ node: 'n1', availableMb: 3072, reservedMb: 512, totalMb: 4096, fits: true, warnings: [] },
		{
			node: 'n2',
			availableMb: 512,
			reservedMb: 1024,
			totalMb: 2048,
			fits: false,
			warnings: [{ code: 'LOW_RAM', container: null, message: 'Node n2 ima 512 MB slobodnog RAM-a' }]
		},
		{
			node: 'edge',
			availableMb: 2048,
			reservedMb: 0,
			totalMb: 4096,
			fits: true,
			warnings: [{ code: 'EDGE_SERVICES_DISABLED', container: null, message: 'Servisi na edge nodeu nisu dopušteni' }]
		}
	]
};

function stub(route: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			return route(method, url) ?? json({});
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

describe('ServiceMove', () => {
	it('lateResponseOfPreviousServiceIsIgnored', async () => {
		let releaseOld: (r: Response) => void = () => {};
		const old = new Promise<Response>((r) => (releaseOld = r));
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				if (url === '/api/services/app/move') return old;
				if (url === '/api/services/b/move') {
					return json({ ...OPTIONS, candidates: [{ ...OPTIONS.candidates[0], node: 'nb' }] });
				}
				return json({});
			})
		);
		const r = render(ServiceMove, { service: 'app', node: 'n3' });
		await r.rerender({ service: 'b', node: 'n3' });
		expect(await screen.findByRole('option', { name: /^nb,/ })).toBeInTheDocument();
		// odgovor za prethodni servis stiže kasnije i ne smije prepisati opcije
		releaseOld(json(OPTIONS));
		await new Promise((res) => setTimeout(res, 20));
		expect(screen.queryByRole('option', { name: /^n1,/ })).toBeNull();
		expect(screen.getByRole('option', { name: /^nb,/ })).toBeInTheDocument();
	});

	it('candidatesShowFreeRamAndFit: slobodni RAM, „ne stane“ i procjena zastoja', async () => {
		stub((method, url) => (url === '/api/services/app/move' ? json(OPTIONS) : undefined));
		render(ServiceMove, { service: 'app', node: 'n3' });

		expect(await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' })).toBeInTheDocument();
		expect(screen.getByRole('option', { name: 'n2, slobodno 0,5 G RAM (ne stane)' })).toBeInTheDocument();
		expect(screen.getByRole('option', { name: 'edge, slobodno 2,0 G RAM (nije moguće)' })).toBeInTheDocument();
		expect(screen.getByText(t('servisPremjestanje.zastoj', { min: 6 }))).toBeInTheDocument();
		expect(
			screen.getByText(t('servisPremjestanje.opis', { node: 'n3', podaci: t('servisPremjestanje.podaci', { gb: '4,0' }) }))
		).toBeInTheDocument();
		// bez odabira (trenutni node) nema premještanja
		expect((screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }) as HTMLButtonElement).disabled).toBe(
			true
		);
	});

	it('premješta tek nakon upisa imena i vodi na stranicu posla', async () => {
		const calls = stub((method, url) =>
			url === '/api/services/app/move' ? (method === 'POST' ? json({ jobId: 'j1' }) : json(OPTIONS)) : undefined
		);
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });

		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n1' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }));
		expect(screen.getByText(t('servisPremjestanje.naslov', { ime: 'app', node: 'n1' }))).toBeInTheDocument();
		expect(screen.getByText(t('servisPremjestanje.korakCaddy', { cilj: 'n1' }))).toBeInTheDocument();
		const confirm = screen.getByRole('button', { name: t('servisPremjestanje.potvrdi') }) as HTMLButtonElement;
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('servisPremjestanje.potvrdaPolje')), { target: { value: 'App' } });
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('servisPremjestanje.potvrdaPolje')), { target: { value: 'app' } });
		expect(confirm.disabled).toBe(false);
		await fireEvent.click(confirm);

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		const post = calls.find((c) => c.method === 'POST');
		expect(post?.body).toEqual({ node: 'n1', confirmName: 'app' });
	});

	it('node na koji se ne smije premjestiti prikazuje razlog i ne nudi premještanje', async () => {
		stub((method, url) => (url === '/api/services/app/move' ? json(OPTIONS) : undefined));
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });

		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'edge' } });
		expect(screen.getByRole('alert')).toHaveTextContent('Servisi na edge nodeu nisu dopušteni');
		expect((screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }) as HTMLButtonElement).disabled).toBe(
			true
		);

		// premalo RAM-a samo upozorava
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n2' } });
		expect(screen.getByText('Node n2 ima 512 MB slobodnog RAM-a')).toBeInTheDocument();
		expect((screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }) as HTMLButtonElement).disabled).toBe(
			false
		);
	});

	it('greška premještanja (npr. 422) ostaje u dijalogu', async () => {
		stub((method, url) =>
			url === '/api/services/app/move'
				? method === 'POST'
					? json(
							{
								error: 'neispravno',
								violations: [{ code: 'DATA_DIR_NOT_EMPTY', container: null, message: 'Na nodeu n1 već postoji /srv/app' }]
							},
							422
						)
					: json(OPTIONS)
				: undefined
		);
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n1' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }));
		await fireEvent.input(screen.getByLabelText(t('servisPremjestanje.potvrdaPolje')), { target: { value: 'app' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.potvrdi') }));

		expect(await screen.findByText(/već postoji \/srv\/app/)).toBeInTheDocument();
		expect(goto).not.toHaveBeenCalled();
	});
});

describe('ServiceMove, fix round 1', () => {
	it('problem klastera (nema vjerodajnica za čitanje) priječi premještanje', async () => {
		stub((method, url) =>
			url === '/api/services/app/move'
				? json({
						...OPTIONS,
						problems: [{ code: 'BACKUP_READER_MISSING', container: null, message: 'Vjerodajnice za čitanje nisu postavljene' }]
					})
				: undefined
		);
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n1' } });

		expect(screen.getByRole('alert')).toHaveTextContent('Vjerodajnice za čitanje nisu postavljene');
		expect((screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }) as HTMLButtonElement).disabled).toBe(
			true
		);
	});

	it('dijalog navodi što ciljni node treba', async () => {
		stub((method, url) => (url === '/api/services/app/move' ? json(OPTIONS) : undefined));
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n1' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }));

		expect(screen.getByText(OPTIONS.requirements[0])).toBeInTheDocument();
	});

	it('pažnja prijašnjeg premještanja se odbacuje s „Pregledano“', async () => {
		let dismissed = false;
		const calls = stub((method, url) => {
			if (url === '/api/services/app/move/attention' && method === 'DELETE') {
				dismissed = true;
				return new Response(null, { status: 204 });
			}
			if (url === '/api/services/app/move')
				return json({
					...OPTIONS,
					attention: dismissed
						? []
						: [{ kind: 'move-interrupted', severity: 'warn', message: 'Premještanje prekinuto usred posla (n3 na n1)' }]
				});
			return undefined;
		});
		render(ServiceMove, { service: 'app', node: 'n3' });
		expect(await screen.findByText('Premještanje prekinuto usred posla (n3 na n1)')).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.pregledano') }));

		await waitFor(() => expect(screen.queryByText('Premještanje prekinuto usred posla (n3 na n1)')).toBeNull());
		expect(calls.some((c) => c.method === 'DELETE')).toBe(true);
	});
});

describe('ServiceMove, fix round 2', () => {
	it('nepoznato stanje commita nema „Pregledano“ i priječi novo premještanje', async () => {
		stub((method, url) =>
			url === '/api/services/app/move'
				? json({
						...OPTIONS,
						attention: [{ kind: 'move-commit-unknown', severity: 'error', message: 'Premještanje n3 na n1: stanje commita nije poznato' }]
					})
				: undefined
		);
		render(ServiceMove, { service: 'app', node: 'n3' });
		expect(await screen.findByText('Premještanje n3 na n1: stanje commita nije poznato')).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('servisPremjestanje.pregledano') })).toBeNull();
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n1' } });
		expect((screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }) as HTMLButtonElement).disabled).toBe(
			true
		);
	});
});

describe('ServiceMove, završni pregled', () => {
	it('premještanje koje čeka razrješenje: „Riješeno ručno“ s upisom imena', async () => {
		let resolved = false;
		const calls = stub((method, url) => {
			if (url === '/api/services/app/move/resolve' && method === 'POST') {
				resolved = true;
				return new Response(null, { status: 204 });
			}
			if (url === '/api/services/app/move')
				return json({
					...OPTIONS,
					attention: resolved
						? [{ kind: 'move-failed', severity: 'error', message: 'riješeno ručno (ana)' }]
						: [{ kind: 'move-commit-unknown', severity: 'error', message: 'stanje commita nije poznato' }]
				});
			return undefined;
		});
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByText('stanje commita nije poznato');
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.rijesenoRucno') }));
		const confirm = screen.getByRole('button', { name: t('servisPremjestanje.rijesenoPotvrdi') }) as HTMLButtonElement;
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('servisPremjestanje.rijesenoPolje')), { target: { value: 'app' } });
		expect(confirm.disabled).toBe(false);
		await fireEvent.click(confirm);

		await waitFor(() => expect(screen.getByText('riješeno ručno (ana)')).toBeInTheDocument());
		expect(calls.find((c) => c.method === 'POST')?.body).toEqual({ confirmName: 'app' });
		expect(screen.getByRole('button', { name: t('servisPremjestanje.pregledano') })).toBeInTheDocument();
	});

	it('dijalog ponavlja upozorenje kad servis ne stane', async () => {
		stub((method, url) => (url === '/api/services/app/move' ? json(OPTIONS) : undefined));
		render(ServiceMove, { service: 'app', node: 'n3' });
		await screen.findByRole('option', { name: 'n1, slobodno 3,0 G RAM' });
		await fireEvent.change(screen.getByLabelText(t('servisPremjestanje.odaberi')), { target: { value: 'n2' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPremjestanje.premjesti') }));

		const dialog = screen.getByRole('dialog');
		expect(dialog).toHaveTextContent('Node n2 ima 512 MB slobodnog RAM-a');
	});
});

describe('move helpers', () => {
	it('oznake, blokade i zastoj', () => {
		expect(gb(2970)).toBe('2,9');
		expect(candidateLabel({ node: 'x', availableMb: null, reservedMb: 0, totalMb: null, fits: true, warnings: [] })).toBe(
			t('servisPremjestanje.kandidatNepoznat', { node: 'x' })
		);
		expect(blocking(OPTIONS.candidates[1])).toEqual([]);
		expect(blocking(OPTIONS.candidates[2])).toEqual(['Servisi na edge nodeu nisu dopušteni']);
		expect(downtimeMinutes(360)).toBe(6);
		expect(downtimeMinutes(10)).toBe(1);
		expect(downtimeMinutes(null)).toBeNull();
	});
});
