import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/svelte';
import { tick } from 'svelte';
import { t } from '#lib/i18n/t.ts';
import { clearToasts, toast, toasts } from '#lib/toast.svelte.ts';
import Toasts from '#lib/ui/Toasts.svelte';

beforeEach(() => vi.useFakeTimers());

afterEach(() => {
	clearToasts();
	vi.useRealTimers();
});

describe('toastovi', () => {
	it('okAutoHides', async () => {
		render(Toasts);
		toast('Spremljeno', 'abc1234');
		toast('Pažnja', undefined, 'warn');
		await tick();
		const region = screen.getByRole('status');
		expect(region).toHaveAttribute('aria-live', 'polite');
		expect(region).toHaveTextContent('Spremljeno');
		expect(region).toHaveTextContent('abc1234');
		vi.advanceTimersByTime(4999);
		expect(toasts.list).toHaveLength(2);
		vi.advanceTimersByTime(1);
		await tick();
		expect(toasts.list).toHaveLength(0);
		expect(screen.queryByText('Spremljeno')).toBeNull();
	});

	it('errStays', async () => {
		render(Toasts);
		toast('Restart nije uspio', 'nextcloud', 'err');
		await tick();
		vi.advanceTimersByTime(60_000);
		await tick();
		const alert = screen.getByRole('alert');
		expect(alert).toHaveTextContent('Restart nije uspio');
		await fireEvent.click(screen.getByRole('button', { name: t('toast.zatvori') }));
		expect(screen.queryByRole('alert')).toBeNull();
		expect(toasts.list).toHaveLength(0);
	});

	it('maxFour', async () => {
		render(Toasts);
		toast('greška 1', undefined, 'err');
		for (let i = 1; i <= 5; i++) toast(`ok ${i}`);
		await tick();
		// najviše 4; prvo nestaju najstariji ok i warn, greška ostaje dok je korisnik ne zatvori
		expect(toasts.list.map((x) => x.title)).toEqual(['greška 1', 'ok 3', 'ok 4', 'ok 5']);
		for (let i = 2; i <= 5; i++) toast(`greška ${i}`, undefined, 'err');
		expect(toasts.list.map((x) => x.title)).toEqual(['greška 2', 'greška 3', 'greška 4', 'greška 5']);
		await tick();
		expect(screen.getAllByRole('alert')).toHaveLength(4);
	});
});
