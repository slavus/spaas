import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { poll } from './live.svelte';

let hidden = false;

beforeEach(() => {
	vi.useFakeTimers();
	hidden = false;
	Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
});

afterEach(() => {
	vi.useRealTimers();
});

function setHidden(v: boolean) {
	hidden = v;
	document.dispatchEvent(new Event('visibilitychange'));
}

describe('poll', () => {
	it('prvi poziv odmah, zatim svakih ms; stop zaustavlja', async () => {
		const fn = vi.fn(async () => {});
		const stop = poll(fn, 1000);
		await vi.advanceTimersByTimeAsync(0);
		expect(fn).toHaveBeenCalledTimes(1);
		await vi.advanceTimersByTimeAsync(3000);
		expect(fn).toHaveBeenCalledTimes(4);
		stop();
		await vi.advanceTimersByTimeAsync(5000);
		expect(fn).toHaveBeenCalledTimes(4);
	});

	it('pausesWhenHidden: skrivena kartica ne poziva; vidljiva odmah poziva', async () => {
		const fn = vi.fn(async () => {});
		const stop = poll(fn, 1000);
		await vi.advanceTimersByTimeAsync(0);
		setHidden(true);
		await vi.advanceTimersByTimeAsync(10_000);
		expect(fn).toHaveBeenCalledTimes(1); // zakazani poziv nakon 1 s vidi skrivenu karticu i staje
		const before = fn.mock.calls.length;
		await vi.advanceTimersByTimeAsync(10_000);
		expect(fn).toHaveBeenCalledTimes(before);
		setHidden(false);
		await vi.advanceTimersByTimeAsync(0);
		expect(fn).toHaveBeenCalledTimes(before + 1);
		stop();
	});

	it('noOverlap: novi poziv ne kreće dok prethodni traje', async () => {
		let resolve: () => void = () => {};
		let active = 0;
		let maxActive = 0;
		const fn = vi.fn(
			() =>
				new Promise<void>((r) => {
					active++;
					maxActive = Math.max(maxActive, active);
					resolve = () => {
						active--;
						r();
					};
				})
		);
		const stop = poll(fn, 1000);
		await vi.advanceTimersByTimeAsync(5000);
		expect(fn).toHaveBeenCalledTimes(1);
		resolve();
		await vi.advanceTimersByTimeAsync(1000);
		expect(fn).toHaveBeenCalledTimes(2);
		expect(maxActive).toBe(1);
		stop();
	});
});
