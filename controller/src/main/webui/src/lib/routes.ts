import { api, type PeerSaved, type ProbeResult } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';

/** WireGuard port edgea (WgConfig.PORT). */
export const WG_PORT = 51820;

export interface KeyPair {
	/** base64 od 32 bajta, kao `wg genkey`; nikad ne napušta preglednik */
	privateKey: string;
	/** base64 od 32 bajta, kao `wg pubkey` */
	publicKey: string;
}

function b64urlToB64(s: string): string {
	const b = s.replace(/-/g, '+').replace(/_/g, '/');
	return b + '='.repeat((4 - (b.length % 4)) % 4);
}

/**
 * Par X25519 ključeva kroz WebCrypto (Chrome 133+, Firefox 130+, Safari 17+). WireGuard privatni ključ je sirovi
 * skalar od 32 bajta (JWK `d`), javni je JWK `x`; WireGuard skalar sam „clampa“, kao i X25519 u WebCryptu.
 */
export async function generateKeyPair(): Promise<KeyPair> {
	const pair = (await crypto.subtle.generateKey({ name: 'X25519' }, true, ['deriveBits'])) as CryptoKeyPair;
	const jwk = await crypto.subtle.exportKey('jwk', pair.privateKey);
	if (!jwk.d || !jwk.x) throw new Error('X25519 ključ nije izvezen');
	return { privateKey: b64urlToB64(jwk.d), publicKey: b64urlToB64(jwk.x) };
}

/** Podržava li preglednik X25519 u WebCryptu; bez toga se javni ključ lijepi ručno (`wg genkey | wg pubkey`). */
export async function keyGenSupported(): Promise<boolean> {
	try {
		await generateKeyPair();
		return true;
	} catch {
		return false;
	}
}

export interface DeviceConfig {
	privateKey: string;
	ip: string;
	edgePublicKey: string;
	edgeEndpoint: string;
	edgeIp: string;
	keepalive?: number | null;
}

/**
 * `wg0.conf` vanjskog uređaja: edge je jedini peer i kroz tunel ide samo adresa edgea (nodeovi međusobno ne
 * razgovaraju, a cijela WireGuard podmreža se namjerno ne nudi).
 */
export function deviceConfig(c: DeviceConfig): string {
	let out =
		'[Interface]\n' +
		`PrivateKey = ${c.privateKey}\n` +
		`Address = ${c.ip}/32\n\n` +
		'[Peer]\n' +
		`PublicKey = ${c.edgePublicKey}\n` +
		`Endpoint = ${c.edgeEndpoint.includes(':') ? `[${c.edgeEndpoint}]` : c.edgeEndpoint}:${WG_PORT}\n` +
		`AllowedIPs = ${c.edgeIp}/32\n`;
	if (c.keepalive) out += `PersistentKeepalive = ${c.keepalive}\n`;
	return out;
}

export interface PeerInput {
	subnets: string[];
	endpoint: string | null;
	keepalive: number | null;
	/** javne podmreže iza peera (inače samo privatne) */
	allowPublic: boolean;
}

/** Neispravan unos u obrascu: poruka je već na hrvatskom i prikazuje se kakva jest. */
export class InputError extends Error {}

/**
 * Keepalive iz polja (input type=number daje broj, prazno polje prazan tekst ili null): cijeli broj 0–65535 ili null.
 *
 * @throws InputError za sve drugo (npr. „abc“, 2.5, NaN)
 */
export function keepaliveValue(v: string | number | null | undefined): number | null {
	if (v === null || v === undefined) return null;
	const s = String(v).trim();
	if (s === '') return null;
	const n = Number(s);
	if (!/^\d+$/.test(s) || !Number.isInteger(n) || n < 0 || n > 65535) {
		throw new InputError(t('rute.keepaliveNeispravan'));
	}
	return n;
}

export interface CreatedPeer {
	saved: PeerSaved;
	/** null kad je javni ključ zalijepljen (privatni je na uređaju) */
	privateKey: string | null;
	config: string;
}

/**
 * Sprema peer: bez `pastedPublicKey` par ključeva nastaje ovdje, a kontroler dobiva samo javni ključ. Privatni ključ je
 * samo u vraćenoj konfiguraciji (prikazuje se jednom).
 */
export async function createPeer(
	name: string,
	input: PeerInput,
	expectedHead: string | null,
	pastedPublicKey?: string,
	/** već generiran par (ponovni pokušaj nakon 409 ne mijenja ključ) */
	keyPair?: KeyPair
): Promise<CreatedPeer> {
	const pair = pastedPublicKey ? null : (keyPair ?? (await generateKeyPair()));
	const publicKey = pair ? pair.publicKey : pastedPublicKey!.trim();
	const saved = await api.savePeer(name, {
		publicKey,
		subnets: input.subnets,
		endpoint: input.endpoint,
		keepalive: input.keepalive,
		allowPublic: input.allowPublic,
		expectedHead
	});
	const config = deviceConfig({
		privateKey: pair ? pair.privateKey : t('rute.privatniKljucUredaja'),
		ip: saved.peer.ip,
		edgePublicKey: saved.edgePublicKey,
		edgeEndpoint: saved.edgeEndpoint,
		edgeIp: saved.edgeIp,
		keepalive: saved.peer.keepalive
	});
	return { saved, privateKey: pair ? pair.privateKey : null, config };
}

/** Podmreže iz teksta (novi red, zarez ili razmak). */
export function parseSubnets(text: string): string[] {
	return text
		.split(/[\s,]+/)
		.map((s) => s.trim())
		.filter((s) => s.length > 0);
}

/** Zaglavlja `Ime: vrijednost`, jedno po retku; prazno je null. */
export function parseHeaders(text: string): Record<string, string> | null {
	const out: Record<string, string> = {};
	for (const line of text.split('\n')) {
		const i = line.indexOf(':');
		if (!line.trim()) continue;
		if (i < 0) {
			out[line.trim()] = '';
			continue;
		}
		out[line.slice(0, i).trim()] = line.slice(i + 1).trim();
	}
	return Object.keys(out).length ? out : null;
}

export function headersText(h: Record<string, string> | null | undefined): string {
	return h ? Object.entries(h).map(([k, v]) => `${k}: ${v}`).join('\n') : '';
}

export function handshakeLabel(age: number | null | undefined): string {
	if (age === null || age === undefined) return t('rute.handshakeNikad');
	if (age < 60) return t('rute.handshakeS', { n: age });
	if (age < 3600) return t('rute.handshakeMin', { n: Math.floor(age / 60) });
	return t('rute.handshakeH', { n: Math.floor(age / 3600) });
}

const PROBE_ERRORS = ['dns', 'connect', 'timeout', 'tls', 'no-response', 'edge', 'invalid', 'udp', 'error'];

export function probeLabel(p: ProbeResult): string {
	if (p.httpCode !== null) return t('rute.dosegKod', { kod: p.httpCode });
	if (p.open === true) return t('rute.dosegOtvoreno');
	const e = p.error && PROBE_ERRORS.includes(p.error) ? p.error : 'error';
	return t(`rute.dosegGreska.${e}`);
}

/** Preuzimanje teksta kao datoteke (npr. wg0.conf), bez slanja kontroleru. */
export function download(text: string, filename: string): void {
	const url = URL.createObjectURL(new Blob([text], { type: 'text/plain' }));
	const a = document.createElement('a');
	a.href = url;
	a.download = filename;
	document.body.appendChild(a);
	a.click();
	a.remove();
	setTimeout(() => URL.revokeObjectURL(url), 1000);
}
