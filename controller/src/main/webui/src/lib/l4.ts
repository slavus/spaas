import type { L4Tls, L4View } from './api';

/** Kao L4Ports.RESERVED na kontroleru: SSH, HTTP(S) Caddyja, Caddy admin API, WireGuard. */
export const RESERVED_PORTS = [22, 80, 443, 2019, 51820];

/** Kao ComposeValidator.HOSTNAME: RFC 1123 oznake, vršna domena slovima. */
const HOSTNAME = /^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;

export interface L4Draft {
	port: number;
	protocol: 'tcp' | 'udp';
	tls: L4Tls;
	/** prazno: bez SNI-ja */
	sni: string;
}

/**
 * Ključ poruke (`l4.*`) za neispravan L4 zapis ili null; kontroler provjerava isto (i sudare portova).
 * `edgeSshPort`: SSH port edge noda, ako je poznat.
 */
export function l4Error(d: L4Draft, edgeSshPort?: number | null): string | null {
	if (!Number.isInteger(d.port) || d.port < 1 || d.port > 65535) return 'l4.portNeispravan';
	if (RESERVED_PORTS.includes(d.port) || (edgeSshPort != null && d.port === edgeSshPort)) return 'l4.portRezerviran';
	const sni = d.sni.trim().toLowerCase();
	if (d.protocol === 'udp' && d.tls !== 'none') return 'l4.udpBezTls';
	if (sni !== '' && !(HOSTNAME.test(sni) && sni.length <= 253)) return 'l4.sniNeispravan';
	if (d.tls === 'terminate' && sni === '') return 'l4.sniObavezan';
	if (d.tls === 'none' && sni !== '') return 'l4.sniBezTls';
	return null;
}

/** Skup L4 ključeva (`636/tcp`) koje Caddy sada objavljuje. */
export function l4Keys(listeners: L4View[] | null | undefined): string[] {
	return [...new Set((listeners ?? []).map((l) => l.key))];
}

/**
 * Promjena skupa portova kad vlasnik (`mine` za `route:<ime>` ili `<servis>/<i>`) dobije ključeve `next` umjesto
 * dosadašnjih; ostali slušatelji ostaju.
 */
export function ownerChange(
	listeners: L4View[] | null | undefined,
	mine: (owner: string) => boolean,
	next: string[]
): { added: string[]; removed: string[] } {
	const all = listeners ?? [];
	const others = all.filter((l) => !mine(l.owner)).map((l) => l.key);
	return portSetChange(l4Keys(all), [...others, ...next]);
}

/**
 * Što se mijenja u skupu objavljenih portova kad se spremi novo stanje (`after`, s ponavljanjima). Promjena
 * skupa rekreira Caddy kontejner: GUI upozorava na kratak prekid HTTP-a.
 */
export function portSetChange(before: string[], after: string[]): { added: string[]; removed: string[] } {
	const b = new Set(before);
	const a = new Set(after);
	return { added: [...a].filter((k) => !b.has(k)), removed: [...b].filter((k) => !a.has(k)) };
}
