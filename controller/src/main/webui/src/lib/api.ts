import { goto } from '$app/navigation';
import { t } from './i18n/t';

export interface Status {
	head: string | null;
	repoError: string | null;
	driftError: string | null;
	cluster: string | null;
	baseDomain: string | null;
	nodes: string[];
}

export interface ContainerInfo {
	name: string;
	image: string;
	backup: string;
}

export interface ServiceSummary {
	name: string;
	node: string;
	domain: string | null;
	state: 'ok' | 'drift' | 'apply-failed';
	containers: ContainerInfo[];
}

export interface ServiceSpec {
	name: string;
	node: string;
	labels?: Record<string, string> | null;
	domain?: string | null;
	expose?: { container: string; port: number } | null;
	hostPort?: number | null;
	backup?: unknown;
	admins?: string[] | null;
}

/** Za tajne je `value` u odgovoru uvijek null; u zahtjevu null znači "zadrži staru vrijednost". */
export interface EnvEntry {
	key: string;
	value: string | null;
	secret: boolean;
}

export interface ServiceDetail {
	spec: ServiceSpec;
	compose: string;
	env: EnvEntry[];
	head: string;
}

export interface SaveRequest {
	spec: ServiceSpec;
	compose: string;
	/** null zadržava cijeli stari .env */
	env: EnvEntry[] | null;
	message: string;
	apply: boolean;
	expectedHead: string | null;
	/** true za novi servis: kontroler odbija spremanje ako servis već postoji */
	create?: boolean;
}

export interface SaveResponse {
	commit: string;
	applied: boolean;
	applyError: string | null;
}

export interface CommitInfo {
	id: string;
	shortId: string;
	message: string;
	author: string;
	time: string;
	paths: string[];
}

export interface Drift {
	service: string;
	node: string;
	detectedAt: string;
	diff: string;
}

export interface ImportResponse {
	compose: string;
	env: EnvEntry[];
	exposedContainer: string | null;
	exposedPort: number | null;
	notes: string[];
}

export interface Violation {
	code: string;
	container: string | null;
	message: string;
}

export class ApiError extends Error {
	constructor(
		readonly status: number,
		message: string
	) {
		super(message);
	}
}

/** 401: sesija ne postoji ili je istekla. */
export class UnauthorizedError extends ApiError {}

/** 409: remote HEAD se pomaknuo od učitavanja. */
export class ConflictError extends ApiError {
	constructor(
		message: string,
		readonly currentHead: string | null
	) {
		super(409, message);
	}
}

/** 422: popis kršenja pravila ili jedna poruka greške. */
export class ValidationError extends ApiError {
	constructor(
		message: string,
		readonly violations: Violation[]
	) {
		super(422, message);
	}
}

/** Hrvatska poruka za grešku poziva: nedostupan kontroler (fetch baca) ili odgovor s greškom. */
export function describe(e: unknown): string {
	if (e instanceof ApiError) {
		return t('greska.opcenito', { poruka: e.message });
	}
	return t('greska.mreza');
}

interface Options {
	/** false za prijavu: neuspjela prijava ne smije preusmjeravati */
	redirectOn401?: boolean;
}

async function request<T>(method: string, path: string, body?: unknown, opts: Options = {}): Promise<T> {
	const res = await fetch(path, {
		method,
		credentials: 'same-origin',
		headers: body === undefined ? { Accept: 'application/json' } : { 'Content-Type': 'application/json', Accept: 'application/json' },
		body: body === undefined ? undefined : JSON.stringify(body)
	});
	const text = await res.text();
	let data: unknown = null;
	if (text) {
		try {
			data = JSON.parse(text);
		} catch {
			data = { error: text };
		}
	}
	if (res.ok) {
		return data as T;
	}
	const err = (data ?? {}) as { error?: string; violations?: Violation[]; currentHead?: string };
	const message = err.error ?? res.statusText;
	if (res.status === 401) {
		if (opts.redirectOn401 !== false && !location.pathname.startsWith('/login')) {
			await goto('/login');
		}
		throw new UnauthorizedError(401, message);
	}
	if (res.status === 409) {
		throw new ConflictError(message, err.currentHead ?? null);
	}
	if (res.status === 422) {
		throw new ValidationError(message, err.violations ?? []);
	}
	throw new ApiError(res.status, message);
}

const enc = encodeURIComponent;

export const api = {
	login: (username: string, password: string) =>
		request<void>('POST', '/api/auth/login', { username, password }, { redirectOn401: false }),
	logout: () => request<void>('POST', '/api/auth/logout'),
	me: () => request<{ username: string }>('GET', '/api/auth/me'),
	status: () => request<Status>('GET', '/api/status'),
	services: () => request<ServiceSummary[]>('GET', '/api/services'),
	service: (name: string) => request<ServiceDetail>('GET', `/api/services/${enc(name)}`),
	save: (name: string, req: SaveRequest) => request<SaveResponse>('PUT', `/api/services/${enc(name)}`, req),
	history: (limit = 50, service?: string) =>
		request<CommitInfo[]>(
			'GET',
			`/api/history?limit=${limit}${service ? `&service=${enc(service)}` : ''}`
		),
	diff: (id: string) => request<{ diff: string }>('GET', `/api/history/${enc(id)}`),
	drift: () => request<Drift[]>('GET', '/api/drift'),
	acceptDrift: (service: string) => request<{ commit: string }>('POST', `/api/drift/${enc(service)}/accept`),
	overwriteDrift: (service: string) => request<void>('POST', `/api/drift/${enc(service)}/overwrite`),
	importCompose: (name: string, compose: string) =>
		request<ImportResponse>('POST', '/api/import', { name, compose })
};
