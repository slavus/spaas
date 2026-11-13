import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { NetworkPreflight, NetworkStatus } from '#lib/api.ts';
import NetworkSwitch from './NetworkSwitch.svelte';
import { confirmReady, riskCodes } from './network.ts';

type Call = { method: string; url: string; body: unknown };
let calls: Call[] = [];
let status: NetworkStatus;
let preflight: NetworkPreflight;

const CLEAN: NetworkPreflight = { blockers: [], warnings: [], plan: [{ node: 'n2', services: ['app'] }] };

beforeEach(() => {
	calls = [];
	status = { head: 'abc1234', network: 'wireguard', migration: null, jobId: null };
	preflight = CLEAN;
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({ method, url, body: init.body ? JSON.parse(String(init.body)) : null });
			if (url === '/api/cluster/network' && method === 'GET') return new Response(JSON.stringify(status));
			if (url.startsWith('/api/cluster/network/preflight')) return new Response(JSON.stringify(preflight));
			if (url === '/api/cluster/network' || url === '/api/cluster/network/resume')
				return new Response(JSON.stringify({ jobId: 'job-1' }));
			if (url === '/api/jobs/job-1')
				return new Response(
					JSON.stringify({
						id: 'job-1',
						title: 'Mreža',
						status: 'running',
						steps: [{ name: 'Swarm na edgeu edge', status: 'running', detail: '' }],
						log: '',
						startedAt: '2026-11-16T10:00:00Z',
						finishedAt: null
					})
				);
			return new Response('{}');
		})
	);
});

afterEach(() => vi.unstubAllGlobals());

async function openDialog() {
	render(NetworkSwitch, { props: { clusterName: 'test' } });
	const swarm = await screen.findByLabelText(t('klaster.mreze.swarm'));
	await waitFor(() => expect(swarm).not.toBeDisabled());
	await fireEvent.click(swarm);
	await screen.findByTestId('net-plan');
}

function confirmButton() {
	return screen.getByRole('button', { name: t('klaster.mrezaPrebaci') });
}

async function typeName(value: string) {
	await fireEvent.input(screen.getByLabelText(t('klaster.mrezaUpisi', { ime: 'test' })), { target: { value } });
}

describe('NetworkSwitch', () => {
	it('blockersDisableConfirm: blokade crveno, potvrda onemogućena i s upisanim imenom', async () => {
		preflight = {
			blockers: [{ code: 'SWARM_FOREIGN', node: 'n2', message: 'Node n2 je već u drugom swarmu' }],
			warnings: [],
			plan: []
		};
		await openDialog();
		expect(screen.getByTestId('net-blockers')).toHaveTextContent('Node n2 je već u drugom swarmu');
		await typeName('test');
		expect(confirmButton()).toBeDisabled();
		expect(confirmReady(preflight, [], 'test', 'test')).toBe(false);
	});

	it('risksNeedCheckbox: rizik se mora prihvatiti kvačicom i ide u zahtjev', async () => {
		preflight = {
			blockers: [],
			warnings: [{ code: 'FIREWALL_DEFERRED', node: 'n2', message: 'vatrozid odgođen' }],
			plan: [{ node: 'n2', services: ['app'] }]
		};
		await openDialog();
		expect(riskCodes(preflight)).toEqual(['FIREWALL_DEFERRED']);
		await typeName('test');
		expect(confirmButton()).toBeDisabled();
		await fireEvent.click(screen.getByLabelText(t('klaster.mrezaPrihvacam', { rizik: 'FIREWALL_DEFERRED' })));
		expect(confirmButton()).not.toBeDisabled();
		await fireEvent.click(confirmButton());
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		expect(calls.find((c) => c.method === 'POST')).toEqual({
			method: 'POST',
			url: '/api/cluster/network',
			body: { to: 'swarm', expectedHead: 'abc1234', acceptRisks: ['FIREWALL_DEFERRED'] }
		});
		// koraci posla
		expect(await screen.findByTestId('network-job')).toHaveTextContent('Swarm na edgeu edge');
	});

	it('typedNameRequired: potvrda tek s točnim imenom klastera; plan po nodeu s kratkim prekidom', async () => {
		await openDialog();
		expect(screen.getByTestId('net-plan')).toHaveTextContent(t('klaster.mrezaPrekid', { servis: 'app' }));
		expect(confirmButton()).toBeDisabled();
		await typeName('tes');
		expect(confirmButton()).toBeDisabled();
		await typeName('test');
		expect(confirmButton()).not.toBeDisabled();
	});

	it('resumeBannerShown: prijelaz stao na nodeu, Nastavi i Vrati', async () => {
		status = {
			head: 'abc1234',
			network: 'swarm',
			migration: {
				from: 'wireguard',
				to: 'swarm',
				pending: ['n3'],
				done: ['n2'],
				failedNode: 'n3',
				error: 'join nije uspio',
				startedBy: 'ana',
				startedAt: '2026-11-16T10:00:00Z'
			},
			jobId: null
		};
		render(NetworkSwitch, { props: { clusterName: 'test' } });
		const banner = await screen.findByTestId('network-banner');
		expect(banner).toHaveTextContent(t('klaster.mrezaStalo', { node: 'n3', greska: 'join nije uspio' }));
		expect(banner).toHaveTextContent(
			t('klaster.mrezaPrijelaz', {
				od: t('klaster.mreze.wireguard'),
				na: t('klaster.mreze.swarm'),
				gotovo: 1,
				ukupno: 2
			})
		);
		// radio je zaključan dok prijelaz nije dovršen
		expect(screen.getByLabelText(t('klaster.mreze.wireguard'))).toBeDisabled();
		// „Nastavi“ ide kroz ponovljenu provjeru i potvrdu, pa nastavak s prihvaćenim rizicima; oblik provjere je onaj
		// koji poslužitelj vraća za nastavak (prijelaz u tijeku nije blokada, vatrozid je rizik)
		preflight = {
			blockers: [],
			warnings: [{ code: 'FIREWALL_DEFERRED', node: 'n3', message: 'Vatrozid noda n3 nije primijenjen' }],
			plan: [
				{ node: 'n2', services: ['app'] },
				{ node: 'n3', services: ['blog'] }
			]
		};
		await fireEvent.click(screen.getByRole('button', { name: t('klaster.mrezaNastavi') }));
		await screen.findByTestId('net-plan');
		expect(calls.some((c) => c.url === '/api/cluster/network/preflight?to=swarm')).toBe(true);
		expect(screen.queryByTestId('net-blockers')).toBeNull();
		await typeName('test');
		expect(confirmButton()).toBeDisabled();
		await fireEvent.click(screen.getByLabelText(t('klaster.mrezaPrihvacam', { rizik: 'FIREWALL_DEFERRED' })));
		await fireEvent.click(confirmButton());
		await waitFor(() => expect(calls.some((c) => c.url === '/api/cluster/network/resume')).toBe(true));
		expect(calls.find((c) => c.url === '/api/cluster/network/resume')?.body).toEqual({
			expectedHead: 'abc1234',
			acceptRisks: ['FIREWALL_DEFERRED']
		});
	});

	it('revertWithRealPreflightShape: povratak bez blokade prijelaza, nedostupan node kao rizik', async () => {
		status = {
			head: 'abc1234',
			network: 'swarm',
			migration: {
				from: 'wireguard',
				to: 'swarm',
				pending: ['n3'],
				done: ['n2'],
				failedNode: 'n3',
				error: 'join nije uspio',
				startedBy: 'ana',
				startedAt: '2026-11-16T10:00:00Z'
			},
			jobId: null
		};
		// oblik koji poslužitelj vraća za povratak: prijelaz u tijeku nije blokada, nedostupan node je rizik
		preflight = {
			blockers: [],
			warnings: [{ code: 'NODE_UNREACHABLE', node: 'n3', message: 'Node n3 nije dostupan: ssh: no route' }],
			plan: [
				{ node: 'n2', services: ['app'] },
				{ node: 'n3', services: ['blog'] }
			]
		};
		render(NetworkSwitch, { props: { clusterName: 'test' } });
		await fireEvent.click(
			await screen.findByRole('button', { name: t('klaster.mrezaVrati', { mreza: t('klaster.mreze.wireguard') }) })
		);
		await screen.findByTestId('net-plan');
		expect(calls.some((c) => c.url === '/api/cluster/network/preflight?to=wireguard')).toBe(true);
		expect(screen.queryByTestId('net-blockers')).toBeNull();
		await typeName('test');
		expect(confirmButton()).toBeDisabled();
		await fireEvent.click(screen.getByLabelText(t('klaster.mrezaPrihvacam', { rizik: 'NODE_UNREACHABLE' })));
		expect(confirmButton()).not.toBeDisabled();
		await fireEvent.click(confirmButton());
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		expect(calls.find((c) => c.method === 'POST')?.body).toEqual({
			to: 'wireguard',
			expectedHead: 'abc1234',
			acceptRisks: ['NODE_UNREACHABLE']
		});
	});
});
