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
	/** strategija iz labele spaas.backup */
	backup: string;
	/** strategija prepoznata po imageu i volumenima */
	detected?: string;
}

export interface ServiceSummary {
	name: string;
	node: string;
	domain: string | null;
	state: 'ok' | 'drift' | 'apply-failed';
	containers: ContainerInfo[];
	attention?: string[];
	/** kontejner izložen preko Caddyja; null za interni servis */
	exposed?: string | null;
	adoption?: 'managed' | 'unmanaged' | 'converting';
}

export interface ServiceSpec {
	name: string;
	node: string;
	labels?: Record<string, string> | null;
	domain?: string | null;
	expose?: { container: string; port: number } | null;
	hostPort?: number | null;
	backup?: BackupSettings | null;
	admins?: string[] | null;
	adoption?: Adoption | null;
}

/** Bez `adoption` servis je `managed`. */
export interface Adoption {
	state: 'unmanaged' | 'converting' | 'managed';
	sourceDir: string;
	project: string;
	composeFiles: string[];
	originalPorts: string[];
}

export interface NodeSummary {
	name: string;
	address: string;
	edge: boolean;
	basePath: string | null;
	services: string[];
	/** Iz /proc/meminfo (keš 5 min); null kad node nije dostupan. */
	memTotalMb?: number | null;
	memAvailableMb?: number | null;
}

export interface AddNodeRequest {
	name: string;
	address: string;
	port: number;
	user: string;
	hostKey: string;
	basePath: string;
}

export interface Risk {
	level: 'info' | 'warn' | 'danger';
	message: string;
}

export interface NodeContainer {
	id: string;
	name: string;
	service: string | null;
	image: string;
	state: string;
	ports: string[];
	mounts: string[];
	networks: string[];
}

export interface ComposeProject {
	name: string;
	workingDir: string | null;
	configFiles: string[];
	containers: NodeContainer[];
}

export interface Proxy {
	container: string;
	project: string | null;
	image: string;
	configHostPath: string | null;
	networks: string[];
}

export interface DiscoveryReport {
	os: string;
	dockerVersion: string;
	projects: ComposeProject[];
	standalone: NodeContainer[];
	volumes: string[];
	proxies: Proxy[];
	sshd: Record<string, string>;
	authorizedKeys: number;
	/** -1 kad se nije moglo pročitati */
	diskFreeBytes: number;
	firewall: string;
	risks: Risk[];
	warnings: string[];
}

export interface AdoptImportResult {
	commit: string;
	notes: string[];
}

export interface CaddyPlan {
	domains: string[];
	networks: string[];
	warnings: string[];
}

export interface ConvertRequest {
	service: string;
	domain: string | null;
	exposeContainer: string | null;
	exposePort: number | null;
}

export interface ConversionPlan {
	service: string;
	compose: string;
	volumeMoves: string[];
	originalPorts: string[];
	domain: string | null;
	notes: string[];
	/** izvorni direktorij je ujedno direktorij servisa (<basePath>/<servis>) */
	inPlace?: boolean;
}

export interface Keep {
	local: number;
	daily: number;
	weekly: number;
	monthly: number;
}

/** Sekcija `backup` u app.yml; polje koje nedostaje znači zadanu vrijednost. */
export interface BackupSettings {
	mode?: string | null;
	schedule?: string | null;
	keep?: Keep | null;
	verify?: string | null;
	pre?: string[] | null;
	post?: string[] | null;
}

export interface BackupTarget {
	type: string | null;
	url: string;
	defaults: Keep;
	/** cilj je u istom klasteru, pa nije offsite */
	offsiteInCluster: boolean;
}

export interface BackupStep {
	kind: string;
	description: string;
	shell: string;
}

export interface BackupPlan {
	service: string;
	mode: string;
	steps: BackupStep[];
	snapshotTree: string[];
	node: string;
	commit: string;
	keepLocal: number;
	stepsByMode: Record<string, BackupStep[]>;
	postHooks: BackupStep[];
}

export interface Snapshot {
	ts: string;
	status: string;
	sizeBytes: number | null;
	durationSec: number | null;
	commit: string | null;
	/** local | offsite | both */
	location: string;
	verified: boolean;
}

export interface BackupSummary {
	service: string;
	node: string;
	lastStatus: string | null;
	lastTs: string | null;
	lastOkTs: string | null;
	snapshots: number;
	offsite: boolean;
	attention: string[];
	backup: BackupSettings | null;
	verify: boolean;
	/** ista upozorenja kao `attention`, s vrstom i težinom */
	issues: BackupIssue[];
}

export interface BackupIssue {
	/** backup-failed | backup-late | install-failed | maintenance-failed | verify-failed */
	kind: string;
	severity: 'error' | 'warn';
	message: string;
}

export interface RestoreRequest {
	ts: string;
	scope: 'all' | 'db' | 'files';
	target: 'inplace' | 'copy';
	copyNode: string | null;
	confirmName?: string;
}

export interface RestorePlanView {
	steps: string[];
	warnings: string[];
}

export type JobStatus = 'running' | 'ok' | 'failed' | 'rolled-back';

export interface JobStepView {
	name: string;
	status: string;
	detail: string | null;
}

export interface JobSnapshot {
	id: string;
	title: string;
	status: JobStatus;
	steps: JobStepView[];
	log: string;
	startedAt: string;
	finishedAt: string | null;
}

export interface ActionResult {
	ok: boolean;
	output: string;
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
	/** izvorne compose datoteke preuzetog servisa (ime → sadržaj); prazno za ostale */
	sources?: Record<string, string>;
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
		message: string,
		/** oznaka greške u logu kontrolera (500) */
		readonly errorId: string | null = null
	) {
		super(message);
	}
}

/** 401: sesija ne postoji ili je istekla. */
export class UnauthorizedError extends ApiError {}

/** 409: remote HEAD se pomaknuo od učitavanja, ili je servis zauzet (`code` SERVICE_BUSY, npr. vraćanje). */
export class ConflictError extends ApiError {
	constructor(
		message: string,
		readonly currentHead: string | null,
		readonly code: string | null = null
	) {
		super(409, message);
	}

	get busy(): boolean {
		return this.code === 'SERVICE_BUSY';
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
	if (e instanceof ValidationError && e.violations.length > 0) {
		return t('greska.opcenito', { poruka: e.violations.map((v) => v.message).join('; ') });
	}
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
	const err = (data ?? {}) as {
		error?: string;
		violations?: Violation[];
		currentHead?: string;
		code?: string;
		errorId?: string;
	};
	const message = err.error ?? res.statusText;
	if (res.status === 401) {
		if (opts.redirectOn401 !== false && !location.pathname.startsWith('/login')) {
			await goto('/login');
		}
		throw new UnauthorizedError(401, message);
	}
	if (res.status === 409) {
		throw new ConflictError(message, err.currentHead ?? null, err.code ?? null);
	}
	if (res.status === 422) {
		throw new ValidationError(message, err.violations ?? []);
	}
	throw new ApiError(res.status, message, err.errorId ?? null);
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
	/** {@code node}/{@code domain}: pregled za izabrani node (na ne-edge nodeu objava na wg IP-u, bez mreže edge). */
	importCompose: (name: string, compose: string, node?: string, domain?: string | null) =>
		request<ImportResponse>('POST', '/api/import', { name, compose, node, domain }),
	nodes: () => request<NodeSummary[]>('GET', '/api/nodes'),
	probeNode: (address: string, port: number) =>
		request<{ fingerprint: string }>('POST', '/api/nodes/probe', { address, port }),
	addNode: (req: AddNodeRequest) => request<{ commit: string }>('POST', '/api/nodes', req),
	discovery: (node: string) => request<DiscoveryReport>('GET', `/api/nodes/${enc(node)}/discovery`),
	adoptImport: (node: string, project: string, service: string) =>
		request<AdoptImportResult>('POST', '/api/adopt/import', { node, project, service }),
	caddyPlan: (node: string) => request<CaddyPlan>('POST', '/api/adopt/caddy/plan', { node }),
	caddyTakeover: (node: string) => request<{ jobId: string }>('POST', '/api/adopt/caddy/takeover', { node }),
	convertPlan: (req: ConvertRequest) => request<ConversionPlan>('POST', '/api/adopt/convert/plan', req),
	convert: (req: ConvertRequest) => request<{ jobId: string }>('POST', '/api/adopt/convert', req),
	convertAbort: (service: string) =>
		request<{ jobId: string }>('POST', '/api/adopt/convert/abort', { service }),
	job: (id: string) => request<JobSnapshot>('GET', `/api/jobs/${enc(id)}`),
	action: (service: string, action: 'restart' | 'stop' | 'start') =>
		request<ActionResult>('POST', `/api/services/${enc(service)}/actions/${action}`),
	logs: (service: string, tail: number) =>
		request<{ text: string }>('GET', `/api/services/${enc(service)}/logs?tail=${tail}`),
	/** null dok cilj nije postavljen (204) */
	backupTarget: () => request<BackupTarget | null>('GET', '/api/backup/target'),
	putBackupTarget: (target: BackupTarget) => request<{ commit: string }>('PUT', '/api/backup/target', target),
	/** vjerodajnice: GET vraća samo imena ključeva, PUT zamjenjuje sve */
	adminCredentials: () => request<{ keys: string[] }>('GET', '/api/backup/admin-credentials'),
	putAdminCredentials: (env: Record<string, string>) =>
		request<{ commit: string; keys: string[] }>('PUT', '/api/backup/admin-credentials', { env }),
	nodeCredentials: (node: string) => request<{ keys: string[] }>('GET', `/api/nodes/${enc(node)}/backup-credentials`),
	putNodeCredentials: (node: string, env: Record<string, string>) =>
		request<{ commit: string; keys: string[] }>('PUT', `/api/nodes/${enc(node)}/backup-credentials`, { env }),
	backups: () => request<BackupSummary[]>('GET', '/api/backups'),
	snapshots: (service: string) => request<Snapshot[]>('GET', `/api/services/${enc(service)}/backups`),
	backupPlan: (service: string) => request<BackupPlan>('GET', `/api/services/${enc(service)}/backup-plan`),
	runBackup: (service: string) => request<{ jobId: string }>('POST', `/api/services/${enc(service)}/backups/run`),
	verifyBackup: (service: string) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/backups/verify`),
	restorePlan: (service: string, req: RestoreRequest) =>
		request<RestorePlanView>('POST', `/api/services/${enc(service)}/restore/plan`, req),
	restore: (service: string, req: RestoreRequest) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/restore`, req),
	maintenance: (kind: 'check' | 'prune') => request<{ jobId: string }>('POST', `/api/backup/maintenance/${kind}`)
};
