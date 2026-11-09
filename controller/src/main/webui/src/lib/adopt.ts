import type { JobSnapshot, Risk } from './api';

/** Isto pravilo kao AdoptService.deriveName na kontroleru. */
export function deriveServiceName(project: string): string {
	return project
		.toLowerCase()
		.replace(/[_.]/g, '-')
		.replace(/[^a-z0-9-]/g, '')
		.replace(/^-+/, '')
		.replace(/-+$/, '');
}

const LEVELS: Risk['level'][] = ['danger', 'warn', 'info'];

/** Rizici po razini, opasni prvi; prazne razine se izostavljaju. */
export function groupRisks(risks: Risk[]): { level: Risk['level']; risks: Risk[] }[] {
	return LEVELS.map((level) => ({ level, risks: risks.filter((r) => r.level === level) })).filter(
		(g) => g.risks.length > 0
	);
}

/**
 * Imena servisa iz izvornog compose teksta (ključevi ispod `services:` na prvoj razini uvlake).
 * Gruba analiza bez YAML parsera: dovoljna za ponudu izbora, a kad ne uspije korisnik upisuje ime ručno.
 */
export function composeServiceNames(text: string): string[] {
	const names: string[] = [];
	let inServices = false;
	let indent: number | null = null;
	for (const raw of text.split('\n')) {
		const line = raw.replace(/\s+#.*$/, '');
		if (line.trim() === '' || line.trim().startsWith('#')) continue;
		const lead = line.length - line.trimStart().length;
		if (lead === 0) {
			inServices = /^services:\s*$/.test(line);
			indent = null;
			continue;
		}
		if (!inServices) continue;
		if (indent === null) indent = lead;
		const m = lead === indent ? /^\s*["']?([A-Za-z0-9._-]+)["']?:/.exec(line) : null;
		if (m && !names.includes(m[1])) names.push(m[1]);
	}
	return names;
}

const JOB_KEY = 'spaas.convertJob.';

/** Pamti posao usklađivanja servisa u ovoj kartici preglednika (nakon restarta kontrolera posao je nepoznat). */
export function rememberJob(service: string, jobId: string): void {
	try {
		sessionStorage.setItem(JOB_KEY + service, jobId);
	} catch {
		// bez sessionStoragea stranica servisa nudi samo prekid
	}
}

export function rememberedJob(service: string): string | null {
	try {
		return sessionStorage.getItem(JOB_KEY + service);
	} catch {
		return null;
	}
}

/**
 * Prati posao: odmah dohvaća stanje, zatim svakih `intervalMs` dok je status `running`.
 * Greška dohvata ide u `onError` i praćenje se nastavlja. Vraća funkciju za zaustavljanje.
 */
export function pollJob(
	id: string,
	fetchJob: (id: string) => Promise<JobSnapshot>,
	onUpdate: (job: JobSnapshot) => void,
	intervalMs = 2000,
	onError: (e: unknown) => void = () => {}
): () => void {
	let stopped = false;
	let timer: ReturnType<typeof setTimeout> | null = null;

	async function tick() {
		timer = null;
		let again = true;
		try {
			const job = await fetchJob(id);
			if (stopped) return;
			onUpdate(job);
			again = job.status === 'running';
		} catch (e) {
			if (stopped) return;
			onError(e);
		}
		if (again && !stopped) timer = setTimeout(tick, intervalMs);
	}

	timer = setTimeout(tick, 0);
	return () => {
		stopped = true;
		if (timer !== null) clearTimeout(timer);
	};
}
