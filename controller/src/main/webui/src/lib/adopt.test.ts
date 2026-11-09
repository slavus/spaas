import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobSnapshot, Risk } from './api';
import {
	canSaveNode,
	composeServiceNames,
	deriveServiceName,
	groupRisks,
	nodeRequest,
	pollJob,
	type NodeDraft
} from './adopt';

function draft(over: Partial<NodeDraft> = {}): NodeDraft {
	return {
		name: 'web1',
		address: '10.0.0.5',
		port: 22,
		user: 'root',
		fingerprint: 'SHA256:abc',
		fingerprintConfirmed: false,
		basePath: '/srv/spaas',
		...over
	};
}

function job(status: JobSnapshot['status']): JobSnapshot {
	return { id: 'j1', title: 'posao', status, steps: [], log: '', startedAt: '', finishedAt: null };
}

afterEach(() => {
	vi.useRealTimers();
});

describe('adopt.ts', () => {
	it('fingerprint mora biti potvrđen prije spremanja', () => {
		expect(canSaveNode(draft())).toBe(false);
		expect(() => nodeRequest(draft())).toThrow();
		expect(canSaveNode(draft({ fingerprintConfirmed: true, fingerprint: '' }))).toBe(false);
		expect(canSaveNode(draft({ fingerprintConfirmed: true, basePath: 'relativno' }))).toBe(false);

		const ok = draft({ fingerprintConfirmed: true });
		expect(canSaveNode(ok)).toBe(true);
		expect(nodeRequest(ok)).toEqual({
			name: 'web1',
			address: '10.0.0.5',
			port: 22,
			user: 'root',
			hostKey: 'SHA256:abc',
			basePath: '/srv/spaas'
		});
	});

	it('ime servisa izvodi se iz imena projekta kao na kontroleru', () => {
		expect(deriveServiceName('My_Blog.app')).toBe('my-blog-app');
		expect(deriveServiceName('-_wiki!_-')).toBe('wiki');
	});

	it('rizici su grupirani po razini, opasni prvi', () => {
		const risks: Risk[] = [
			{ level: 'info', message: 'a' },
			{ level: 'danger', message: 'b' },
			{ level: 'warn', message: 'c' },
			{ level: 'danger', message: 'd' }
		];
		expect(groupRisks(risks)).toEqual([
			{ level: 'danger', risks: [risks[1], risks[3]] },
			{ level: 'warn', risks: [risks[2]] },
			{ level: 'info', risks: [risks[0]] }
		]);
	});

	it('imena servisa čitaju se iz izvornog composea', () => {
		const yml = 'name: blog\nservices:\n  web:\n    image: nginx\n    ports: ["8080:80"]\n  db:\n    image: postgres\nvolumes:\n  data: {}\n';
		expect(composeServiceNames(yml)).toEqual(['web', 'db']);
		expect(composeServiceNames('nije: compose')).toEqual([]);
	});
});

describe('jobPoll', () => {
	it('jobPoll staje kad posao završi', async () => {
		vi.useFakeTimers();
		const snaps = [job('running'), job('running'), job('rolled-back'), job('ok')];
		const fetchJob = vi.fn(async () => snaps.shift()!);
		const seen: string[] = [];
		pollJob('j1', fetchJob, (s) => seen.push(s.status), 2000);

		await vi.advanceTimersByTimeAsync(0);
		expect(fetchJob).toHaveBeenCalledTimes(1);
		await vi.advanceTimersByTimeAsync(2000);
		expect(fetchJob).toHaveBeenCalledTimes(2);
		await vi.advanceTimersByTimeAsync(2000);
		expect(fetchJob).toHaveBeenCalledTimes(3);
		await vi.advanceTimersByTimeAsync(20000);
		expect(fetchJob).toHaveBeenCalledTimes(3);
		expect(fetchJob).toHaveBeenCalledWith('j1');
		expect(seen).toEqual(['running', 'running', 'rolled-back']);
	});

	it('zaustavljeno praćenje više ne dohvaća posao', async () => {
		vi.useFakeTimers();
		const fetchJob = vi.fn(async () => job('running'));
		const stop = pollJob('j1', fetchJob, () => {}, 2000);
		await vi.advanceTimersByTimeAsync(0);
		stop();
		await vi.advanceTimersByTimeAsync(10000);
		expect(fetchJob).toHaveBeenCalledTimes(1);
	});

	it('greška dohvata javlja se i praćenje se nastavlja', async () => {
		vi.useFakeTimers();
		const fetchJob = vi
			.fn<(id: string) => Promise<JobSnapshot>>()
			.mockRejectedValueOnce(new Error('mreža'))
			.mockResolvedValueOnce(job('ok'));
		const errors: unknown[] = [];
		pollJob('j1', fetchJob, () => {}, 2000, (e) => errors.push(e));
		await vi.advanceTimersByTimeAsync(0);
		expect(errors).toHaveLength(1);
		await vi.advanceTimersByTimeAsync(2000);
		expect(fetchJob).toHaveBeenCalledTimes(2);
		await vi.advanceTimersByTimeAsync(10000);
		expect(fetchJob).toHaveBeenCalledTimes(2);
	});
});
