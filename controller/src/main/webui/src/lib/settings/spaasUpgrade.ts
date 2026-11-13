import type { SelfUpgradeMarker, SelfUpgradeOverview, SelfUpgradePlan } from '#lib/api.ts';

/** Ishod čekanja nakon pokretanja nadogradnje spaasa. */
export type UpgradeOutcome =
	| { status: 'done' | 'rolled-back' | 'failed'; marker: SelfUpgradeMarker }
	| { status: 'timeout' };

export interface WaitDeps {
	/** `GET /api/public`: kontroler odgovara (i za vrijeme restarta baca) */
	publicInfo: () => Promise<unknown>;
	/** `GET /api/system/upgrade` */
	overview: () => Promise<SelfUpgradeOverview>;
	sleep?: (ms: number) => Promise<void>;
	now?: () => number;
}

/** Potvrda je moguća tek kad plan nema blokada. */
export function planReady(plan: SelfUpgradePlan | null): boolean {
	return !!plan && plan.blockers.length === 0;
}

/** Tekst blokade: prijevod koda (kad ga ima) i poruka poslužitelja kao detalj (koji posao, koliko MB…). */
export function blockerDetail(translated: string | null, message: string): string {
	return translated ? `${translated} (${message})` : message;
}

/** Zapis koji treba prikazati kao banner povratka (nadogradnja vraćena ili pomoćni kontejner nije pokrenut). */
export function failedMarker(marker: SelfUpgradeMarker | null | undefined): SelfUpgradeMarker | null {
	return marker && (marker.status === 'rolled-back' || marker.status === 'failed') ? marker : null;
}

/**
 * Ekran čekanja: dok se kontroler ponovno pokreće, zahtjevi ne uspijevaju; kad `GET /api/public` opet odgovori, čita
 * se zapis nadogradnje (novi, tj. različit od `previousId` koji je postojao prije pokretanja) dok ne prestane biti
 * `pending` (novi kontroler ga upiše kao `done`, a pomoćni kontejner kao
 * `rolled-back` prije pokretanja starog). Greške mreže i 502 kroz Caddy se samo preskaču.
 */
export async function waitForUpgrade(
	previousId: string | null,
	deps: WaitDeps,
	intervalMs = 3000,
	timeoutMs = 12 * 60 * 1000
): Promise<UpgradeOutcome> {
	const sleep = deps.sleep ?? ((ms: number) => new Promise<void>((r) => setTimeout(r, ms)));
	const now = deps.now ?? (() => Date.now());
	const end = now() + timeoutMs;
	while (now() < end) {
		await sleep(intervalMs);
		try {
			await deps.publicInfo();
			const o = await deps.overview();
			const m = o.marker;
			if (m && m.id !== previousId && m.status !== 'pending') return { status: m.status, marker: m };
		} catch {
			// kontroler se još pokreće
		}
	}
	return { status: 'timeout' };
}
