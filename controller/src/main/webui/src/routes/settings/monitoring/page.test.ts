import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/monitoring'), params: {} } }));

const { default: Page } = await import('./+page.svelte');

const VIEW = {
	head: 'abc123',
	config: {
		thresholds: { cpu: 75, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 },
		nodes: { n2: { cpu: 90, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 } },
		notifications: {
			minSeverity: 'error',
			kinds: ['node-disk', 'cert-expiring'],
			repeatHours: 24,
			resolved: true,
			email: { host: 'smtp.example.com', port: 587, security: 'starttls', user: 'spaas', from: 'spaas@example.com', to: ['ops@example.com'] },
			webhook: { format: 'generic' },
			allowHosts: []
		}
	},
	error: null,
	secrets: { smtpPassword: true, webhookUrl: true, webhookHost: 'hooks.example.net', webhookSecret: false, error: null },
	overrides: { n2: { cpu: 90, mem: null, disk: null, diskCritical: null, cpuWindowMinutes: null } }
};

type Call = { method: string; url: string; body: unknown };
let calls: Call[] = [];
let view: Record<string, unknown> = VIEW;
let putResponse: () => Response = () => new Response(JSON.stringify({ commit: 'def4567890' }), { status: 200 });
let testResponse: () => Response = () => new Response(JSON.stringify({ ok: true, error: null }), { status: 200 });

beforeEach(() => {
	calls = [];
	view = VIEW;
	putResponse = () => new Response(JSON.stringify({ commit: 'def4567890' }), { status: 200 });
	testResponse = () => new Response(JSON.stringify({ ok: true, error: null }), { status: 200 });
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({ method, url, body: init.body ? JSON.parse(String(init.body)) : null });
			if (url === '/api/monitoring' && method === 'GET') return new Response(JSON.stringify(view), { status: 200 });
			if (url === '/api/monitoring' && method === 'PUT') return putResponse();
			if (url === '/api/monitoring/test') return testResponse();
			if (url === '/api/monitoring/log')
				return new Response(
					JSON.stringify([{ id: 1, ts: 1_700_000_000, channel: 'webhook', event: 'digest', items: 3, ok: false, error: 'HTTP 503' }]),
					{ status: 200 }
				);
			return new Response('{}', { status: 200 });
		})
	);
});

afterEach(() => vi.unstubAllGlobals());

const field = (key: string) => screen.getByLabelText(t(key)) as HTMLInputElement;

describe('Postavke → Nadzor', () => {
	it('secretsWriteOnly: tajne se ne popunjavaju; prazno polje ih ne mijenja', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		const pass = field('nadzor.smtpLozinka');
		expect(pass.type).toBe('password');
		expect(pass.value).toBe('');
		expect(screen.getByTestId('smtp-password-state')).toHaveTextContent(t('nadzor.postavljeno'));
		expect(field('nadzor.webhookTajna').value).toBe('');
		expect(screen.getByTestId('webhook-secret-state')).toHaveTextContent(t('nadzor.nijePostavljeno'));
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!.body as Record<string, unknown>;
		expect(put.smtpPassword).toBeNull();
		expect(put.webhookUrl).toBeNull();
		expect(put.webhookSecret).toBeNull();
		expect(put.expectedHead).toBe('abc123');
		expect((put.config as { notifications: unknown }).notifications).toBeTruthy();
		const { toasts, clearToasts } = await import('#lib/toast.svelte.ts');
		const saved = t('nadzor.spremljeno', { commit: 'def4567' });
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(saved));
		expect(screen.queryByText(saved)).toBeNull();
		clearToasts();
	});

	it('webhookShowsHostOnly: URL webhooka se ne prikazuje, samo host', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		expect(field('nadzor.webhookUrl').value).toBe('');
		expect(screen.getByTestId('webhook-url-state')).toHaveTextContent(t('nadzor.webhookHost', { host: 'hooks.example.net' }));
	});

	it('recipientsHint: upozorava da obavijesti nose sve stavke (i skrivene servise)', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		expect(screen.getByText(t('nadzor.obavijestiPrimatelji'))).toBeInTheDocument();
	});

	it('brisanje tajne traži potvrdu i šalje prazan tekst', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByLabelText(t('nadzor.obrisiWebhook')));
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		const dialog = await screen.findByRole('alertdialog');
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(within(dialog).getByRole('button', { name: t('nadzor.spremiDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect((calls.find((c) => c.method === 'PUT')!.body as { webhookUrl: string }).webhookUrl).toBe('');
	});

	it('testButtonShowsResult: probni webhook i e-mail pokazuju ishod', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.probniWebhook') }));
		expect(await screen.findByText(t('nadzor.probaUspjela'))).toBeInTheDocument();
		expect(calls.find((c) => c.url === '/api/monitoring/test')!.body).toEqual({ channel: 'webhook' });
		testResponse = () => new Response(JSON.stringify({ ok: false, error: 'SMTP 535' }), { status: 200 });
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.probniEmail') }));
		expect(await screen.findByText(t('nadzor.probaNeuspjela', { greska: 'SMTP 535' }))).toBeInTheDocument();
		// zadnja slanja iz loga
		expect(screen.getByTestId('notify-log')).toHaveTextContent('HTTP 503');
	});

	it('targetNotAllowedOnField: greška odredišta stoji kod polja', async () => {
		putResponse = () =>
			new Response(
				JSON.stringify({
					violations: [
						{
							code: 'NOTIFY_TARGET_NOT_ALLOWED',
							container: null,
							message: 'Obavijesti na unutarnje adrese nisu dopuštene: smtp.example.com (10.0.0.5)'
						}
					]
				}),
				{ status: 422 }
			);
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		const err = await screen.findByTestId('err-email-host');
		expect(err).toHaveTextContent('nisu dopuštene: smtp.example.com');
		expect(screen.queryByTestId('err-webhook-url')).toBeNull();
	});

	it('readOnlyInViewAs: sve je onemogućeno', async () => {
		session.me = { ...session.me!, viewAs: 'ana' };
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		expect(screen.getByRole('button', { name: t('nadzor.spremi') })).toBeDisabled();
		expect(screen.getByRole('button', { name: t('nadzor.probniWebhook') })).toBeDisabled();
		expect(field('nadzor.smtpHost')).toBeDisabled();
		expect(screen.getAllByRole('slider').every((s) => (s as HTMLInputElement).disabled)).toBe(true);
		expect(screen.getByRole('button', { name: t('nadzor.probniEmail') })).toBeDisabled();
		session.me = { ...session.me!, viewAs: null };
	});
});

describe('kartica Nadzor', () => {
	it('uz cluster.settings u karticama Postavki', async () => {
		const { settingsTabs } = await import('#lib/access.ts');
		expect(settingsTabs(session.me).map((x) => x.href)).toContain('/settings/monitoring');
		expect(settingsTabs({ ...session.me!, cluster: ['users.manage'] }).map((x) => x.href)).not.toContain('/settings/monitoring');
	});
});

describe('targetField', () => {
	it('poruka o SMTP-u ili hostu e-pošte ide uz e-poštu, inače uz webhook', async () => {
		const { targetField } = await import('#lib/monitoring.ts');
		expect(targetField('SMTP je dopušten samo na port 25', null, null)).toBe('email');
		expect(targetField('Webhook mora biti https', 'smtp.x.hr', null)).toBe('webhook');
		expect(targetField('nisu dopuštene: hooks.x.net (10.0.0.1)', 'smtp.x.hr', 'https://hooks.x.net/abc')).toBe('webhook');
		expect(targetField('nisu dopuštene: smtp.x.hr (10.0.0.1)', 'smtp.x.hr', 'hooks.x.net')).toBe('email');
	});
});

describe('Postavke → Nadzor (popravci)', () => {
	const put = () => calls.filter((c) => c.method === 'PUT').at(-1)?.body as Record<string, unknown> | undefined;

	it('deleteAllSecrets: „obriši sve tajne“ uz potvrdu šalje tri prazna teksta', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.obrisiSve') }));
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		const dialog = await screen.findByRole('alertdialog');
		await fireEvent.click(within(dialog).getByRole('button', { name: t('nadzor.spremiDa') }));
		await waitFor(() => expect(put()).toBeTruthy());
		expect([put()!.smtpPassword, put()!.webhookUrl, put()!.webhookSecret]).toEqual(['', '', '']);
	});

	it('nečitljiv notify.age: kvačice brisanja vidljive i za tajne koje nisu „postavljene“', async () => {
		view = {
			...VIEW,
			secrets: { smtpPassword: false, webhookUrl: false, webhookHost: null, webhookSecret: false, error: 'age: ključ ne odgovara' }
		};
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		expect(screen.getByLabelText(t('nadzor.obrisiLozinku'))).toBeInTheDocument();
		expect(screen.getByLabelText(t('nadzor.obrisiWebhook'))).toBeInTheDocument();
		expect(screen.getByLabelText(t('nadzor.obrisiTajnu'))).toBeInTheDocument();
	});

	it('conflictKeepsForm: 409 ostavlja obrazac, „učitaj ponovno“ osvježava HEAD', async () => {
		putResponse = () => new Response(JSON.stringify({ error: 'konflikt', currentHead: 'new' }), { status: 409 });
		render(Page);
		const host = await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.input(host, { target: { value: 'mail.example.org' } });
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		expect(await screen.findByText(t('nadzor.konflikt'))).toBeInTheDocument();
		view = { ...VIEW, head: 'novi-head' };
		putResponse = () => new Response(JSON.stringify({ commit: 'abcdef1234' }), { status: 200 });
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.ucitajPonovno') }));
		await waitFor(() => expect(screen.queryByText(t('nadzor.konflikt'))).toBeNull());
		// obrazac je zadržao izmjenu
		expect(screen.getByDisplayValue('mail.example.org')).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		await waitFor(() => expect(put()?.expectedHead).toBe('novi-head'));
		const email = (put()!.config as { notifications: { email: { host: string } } }).notifications.email;
		expect(email.host).toBe('mail.example.org');
	});

	it('invalidMonitoringYmlNeedsConfirmation', async () => {
		view = { ...VIEW, error: 'nepoznat ključ foo' };
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		const dialog = await screen.findByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('nadzor.potvrdaNeispravno'));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
	});

	it('emptyOverrideFallsBackToGlobal: prazno polje nadjačavanja preuzima globalnu vrijednost', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		const cpu = screen.getByLabelText(`n2: ${t('nadzor.cpu')}`) as HTMLInputElement;
		expect(cpu.value).toBe('90');
		await fireEvent.input(cpu, { target: { value: '' } });
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		await waitFor(() => expect(put()).toBeTruthy());
		const nodes = (put()!.config as { nodes: Record<string, { cpu: number }> }).nodes;
		expect(nodes.n2.cpu).toBe(75);
		expect((put()!.overrides as Record<string, { cpu: number | null }>).n2.cpu).toBeNull();
	});

	it('webhook URL ne nudi spremanje lozinke; gumbi proba navode spremljene postavke', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		expect(field('nadzor.webhookUrl').getAttribute('autocomplete')).toBe('new-password');
		expect(screen.getAllByText(t('nadzor.probaSpremljeno'))).toHaveLength(2);
	});
});

describe('Postavke → Nadzor (završni popravci)', () => {
	const put = () => calls.filter((c) => c.method === 'PUT').at(-1)?.body as Record<string, unknown> | undefined;

	it('inheritedOverrideFollowsGlobal: polje bez nadjačanja je „globalno“ i prati podignut globalni prag', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		const mem = screen.getByLabelText(`n2: ${t('nadzor.ram')}`) as HTMLInputElement;
		expect(mem.value).toBe('');
		expect(mem.placeholder).toBe(t('nadzor.globalno', { v: 75 }));
		const slider = screen.getAllByRole('slider').find((x) => x.getAttribute('aria-label') === t('nadzor.ram'))!;
		await fireEvent.input(slider, { target: { value: '85' } });
		expect(mem.placeholder).toBe(t('nadzor.globalno', { v: 85 }));
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		await waitFor(() => expect(put()).toBeTruthy());
		expect(put()!.overrides).toEqual({ n2: { cpu: 90, mem: null, disk: null, diskCritical: null, cpuWindowMinutes: null } });
		const nodes = (put()!.config as { nodes: Record<string, { mem: number; cpu: number }> }).nodes;
		expect(nodes.n2).toMatchObject({ cpu: 90, mem: 85 });
	});

	it('kritični disk ispod diska u nadjačanju gasi spremanje', async () => {
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.input(screen.getByLabelText(`n2: ${t('nadzor.diskKriticno')}`), { target: { value: '50' } });
		expect(screen.getByRole('button', { name: t('nadzor.spremi') })).toBeDisabled();
		expect(screen.getByTestId('disk-invalid')).toBeInTheDocument();
	});

	it('bez URL-a webhooka oblik se ne šalje', async () => {
		view = { ...VIEW, secrets: { ...VIEW.secrets, webhookUrl: false, webhookHost: null } };
		render(Page);
		await screen.findByDisplayValue('smtp.example.com');
		await fireEvent.click(screen.getByRole('button', { name: t('nadzor.spremi') }));
		await waitFor(() => expect(put()).toBeTruthy());
		expect((put()!.config as { notifications: { webhook: unknown } }).notifications.webhook).toBeNull();
	});
});
