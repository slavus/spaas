import { SETUP_HEADER, type PublicInfo, type SetupRepoProbe, type SetupRequest } from './api';

export { SETUP_HEADER };

/**
 * Čarobnjak postavljanja (`/setup`): token iz fragmenta URL-a (`/setup#<token>`, ispisuje ga install.sh) ide samo u
 * zaglavlje zahtjeva. Fragment preglednik nikad ne šalje poslužitelju, a stranica ga odmah briše iz adresne trake.
 */

/** Token iz `location.hash` (base64url, 20–128 znakova) ili null. */
export function tokenFromFragment(hash: string): string | null {
	const t = hash.startsWith('#') ? hash.slice(1) : hash;
	return /^[A-Za-z0-9_-]{20,128}$/.test(t) ? t : null;
}

/** Git korak: adresa, rezultat probe za tu adresu i potvrda otiska. */
export interface GitStep {
	repo: string;
	probe: (SetupRepoProbe & { repo: string }) | null;
	confirmed: boolean;
}

export interface SetupForm {
	baseDomain: string;
	acmeEmail: string;
	tls: 'dns' | 'internal';
	dnsProvider: string;
	dnsValues: Record<string, string>;
	git: GitStep;
	adminPassword: string;
	adminPassword2: string;
	language: string;
	/** javna adresa edgea: WireGuard endpoint ostalih nodeova (install.sh je predlaže, `SetupInfo.publicAddress`) */
	publicAddress: string;
}

/** Najkraća lozinka (`LoginService.MIN_PASSWORD`). */
export const MIN_PASSWORD = 12;

/**
 * Može li se dalje s gitom: proba je za upisanu adresu, otisak SSH host ključa je potvrđen (bez TOFU-a) i deploy ključ
 * nije odbijen. `file://` (razvoj) nema host ključa.
 */
export function gitReady(g: GitStep): boolean {
	const p = g.probe;
	if (!p || p.repo !== g.repo.trim()) return false;
	if (p.reachable === false) return false;
	if (p.hostKey) return g.confirmed;
	return p.reachable === true || p.fingerprint === null;
}

/**
 * Javna adresa edgea: IPv4 ili ime hosta, ne adresa koju vidi samo ovaj host (kao `NodeConfig.isValidPublicAddress`).
 */
export function validPublicAddress(a: string): boolean {
	const l = a.trim().toLowerCase();
	if (!/^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$/.test(l) || l.includes('..')) return false;
	if (['host.docker.internal', 'localhost', '0.0.0.0'].includes(l) || l.endsWith('.localhost')) return false;
	if (/^[0-9.]+$/.test(l)) {
		const parts = l.split('.');
		return parts.length === 4 && parts.every((p) => Number(p) <= 255) && parts[0] !== '127';
	}
	return true;
}

export function domainStepReady(f: SetupForm): boolean {
	return (
		/^[a-z0-9.-]+\.[a-z]{2,}$/i.test(f.baseDomain.trim()) &&
		/^\S+@\S+\.\S+$/.test(f.acmeEmail.trim()) &&
		validPublicAddress(f.publicAddress)
	);
}

export function dnsStepReady(f: SetupForm): boolean {
	if (f.tls === 'internal') return true;
	const keys = Object.keys(f.dnsValues);
	return f.dnsProvider !== '' && keys.length > 0 && keys.every((k) => f.dnsValues[k].trim() !== '');
}

export function adminStepReady(f: SetupForm): boolean {
	return f.adminPassword.length >= MIN_PASSWORD && f.adminPassword === f.adminPassword2 && f.language !== '';
}

/** Svi koraci su ispunjeni. */
export function canFinish(f: SetupForm): boolean {
	return domainStepReady(f) && dnsStepReady(f) && gitReady(f.git) && adminStepReady(f);
}

/** Zahtjev `POST /api/setup`: DNS vrijednosti samo uz DNS način, host ključ samo kad ga je proba dala. */
export function setupRequest(f: SetupForm): SetupRequest {
	const dns = f.tls === 'dns';
	return {
		baseDomain: f.baseDomain.trim().toLowerCase(),
		acmeEmail: f.acmeEmail.trim(),
		tls: f.tls,
		dnsProvider: dns ? f.dnsProvider : null,
		dnsValues: dns ? Object.fromEntries(Object.entries(f.dnsValues).map(([k, v]) => [k, v.trim()])) : {},
		repo: f.git.repo.trim(),
		repoHostKey: f.git.probe?.hostKey ?? null,
		adminPassword: f.adminPassword,
		language: f.language,
		publicAddress: f.publicAddress.trim()
	};
}

/**
 * Nakon postavljanja kontroler izlazi i Docker ga ponovno pokreće. Stari proces već odgovara `setupRequired: false`
 * dok još nije izašao, pa se čeka **novi** proces (`bootId` različit od `oldBootId`) koji kaže `setupRequired: false`;
 * greške za vrijeme restarta se preskaču. False kad se to ne dogodi u `timeoutMs`.
 */
export async function waitForRestart(
	oldBootId: string | null,
	publicInfo: () => Promise<PublicInfo>,
	sleep: (ms: number) => Promise<void> = (ms) => new Promise((r) => setTimeout(r, ms)),
	timeoutMs = 180_000,
	now: () => number = Date.now
): Promise<boolean> {
	const step = 2000;
	const start = now();
	let waited = 0;
	for (;;) {
		try {
			const p = await publicInfo();
			if (!p.setupRequired && p.bootId !== oldBootId) return true;
		} catch {
			// kontroler se upravo ponovno pokreće
		}
		await sleep(step);
		waited += step;
		if (Math.max(now() - start, waited) >= timeoutMs) return false;
	}
}
