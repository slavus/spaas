import { untrack } from 'svelte';

/**
 * Periodično osvježavanje (npr. metrike svakih 15 s): prvi poziv odmah, zatim svakih `ms`. Dok je kartica skrivena
 * (`document.hidden`) poziva nema; kad postane vidljiva, poziv ide odmah. Poziv se ne pokreće dok prethodni traje.
 * Vraća funkciju za zaustavljanje; u komponenti `$effect(() => poll(load, 15_000))` zaustavlja pri uništenju.
 * Poziv ne prati reaktivno stanje (`untrack`), pa čitanje stanja u `fn` ne ponavlja efekt.
 */
export function poll(fn: () => Promise<void>, ms: number): () => void {
	let running = false;
	let stopped = false;
	let timer: ReturnType<typeof setTimeout> | null = null;

	const hidden = () => typeof document !== 'undefined' && document.hidden;

	function schedule() {
		if (timer) clearTimeout(timer);
		timer = stopped ? null : setTimeout(tick, ms);
	}

	async function tick() {
		timer = null;
		if (stopped) return;
		if (hidden()) return; // nastavlja se na visibilitychange
		if (running) {
			schedule();
			return;
		}
		running = true;
		try {
			await untrack(fn);
		} catch {
			// greška je posao pozivatelja (prikaz); osvježavanje se nastavlja
		} finally {
			running = false;
		}
		if (!stopped && !hidden()) schedule();
	}

	function onVisibility() {
		if (stopped || hidden()) return;
		if (timer) clearTimeout(timer);
		timer = null;
		void tick();
	}

	if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVisibility);
	void tick();

	return () => {
		stopped = true;
		if (timer) clearTimeout(timer);
		timer = null;
		if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVisibility);
	};
}
