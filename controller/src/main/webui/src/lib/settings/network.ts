import type { NetworkPreflight, NetworkProblem } from '#lib/api.ts';
import { codeText } from '#lib/errorInfo.ts';

/** Mreže klastera redom prikaza; ključ prijevoda `klaster.mreze.<id>`. */
export const NETWORKS = ['wireguard', 'swarm'] as const;

/** Kodovi upozorenja koja admin mora prihvatiti prije prebacivanja. */
export function riskCodes(p: NetworkPreflight | null): string[] {
	return [...new Set((p?.warnings ?? []).map((w) => w.code))];
}

/**
 * Prebacivanje se smije potvrditi: provjera je gotova i nema blokada, svaki rizik je prihvaćen, a upisano ime
 * klastera je točno ime klastera.
 */
export function confirmReady(
	p: NetworkPreflight | null,
	accepted: string[],
	typed: string,
	clusterName: string
): boolean {
	if (!p || p.blockers.length > 0) return false;
	if (!riskCodes(p).every((c) => accepted.includes(c))) return false;
	return clusterName !== '' && typed.trim() === clusterName;
}

/** Tekst nalaza: prijevod koda (izvan hrvatskog) ili poruka poslužitelja. */
export function problemText(p: NetworkProblem): string {
	return codeText(p.code) ?? p.message;
}
