import { goto } from '$app/navigation';
import type { Me } from './access';
import { apiMessage } from './errorInfo';
import { t } from './i18n/t';
import type {
	AttentionItem,
	NodeMetricsAll,
	NodeMetricsView,
	OverviewMetrics,
	Range,
	ServiceMetricsView,
	TrafficView
} from './metrics';

export type { Me } from './access';

export interface Status {
	head: string | null;
	repoError: string | null;
	driftError: string | null;
	cluster: string | null;
	baseDomain: string | null;
	nodes: string[];
	edgeNode?: string | null;
	/** isto što i `edgeNode` (novi naziv: gateway, server na koji ulazi promet) */
	gatewayNode?: string | null;
	/** zadana bazna putanja servisa klastera (`/apps`; klaster postavljen prije plana 13: `/services`) */
	basePath?: string | null;
	/** Docker mreža gatewaya (`spaas-network`; stariji klaster: `edge`) */
	gatewayNetwork?: string | null;
	/** cluster.yml: smiju li novi servisi na gateway */
	allowServicesOnEdge?: boolean;
	/** pažnja klastera (breakglass, LDAP sinkronizacija); samo uz `users.manage` */
	clusterAttention?: Issue[];
	/** zadnji uspješan dohvat repoa (ISO); null kad ga još nije bilo ili bez `node.view` i `svc.view` */
	syncedAt?: string | null;
	/** način mreže klastera (`wireguard`, `swarm`); null kad repo nije čitljiv */
	network?: string | null;
	/** runtime kontejnera (zasad `docker`) */
	runtime?: string;
	/** verzija kontrolera */
	version?: string;
}

/** `GET /api/public`: bez prijave, za stranicu prijave. `setupRequired` puni način postavljanja (Task 11). */
export interface PublicInfo {
	setupRequired: boolean;
	defaultLanguage: string;
	/** nasumičan po procesu kontrolera: nakon postavljanja GUI čeka novi proces */
	bootId: string;
}

/** Zaglavlje s tokenom postavljanja (`SetupResource.HEADER`). */
export const SETUP_HEADER = 'X-Spaas-Setup-Token';

/** `GET /api/setup`: javni ključ kontrolera (deploy ključ), bazna putanja, adresa edgea i DNS provideri. */
export interface SetupInfo {
	sshPublicKey: string;
	basePath: string;
	edgeAddress: string;
	dnsProviders: { id: string; envKeys: string[] }[];
	/** javna adresa edgea koju je install.sh prepoznao (null: nije) */
	publicAddress: string | null;
}

/** `POST /api/setup/repo-probe`: host ključ i otisak; uz potvrđeni ključ i dostupnost deploy ključem. */
export interface SetupRepoProbe {
	hostKey: string | null;
	fingerprint: string | null;
	reachable: boolean | null;
	authFailed: boolean | null;
	error: string | null;
}

export interface SetupRequest {
	baseDomain: string;
	acmeEmail: string;
	tls: 'dns' | 'internal';
	dnsProvider: string | null;
	dnsValues: Record<string, string>;
	repo: string;
	repoHostKey: string | null;
	adminPassword: string;
	language: string;
	publicAddress: string;
}

/** `caddy`: started, skipped (postojeći server) ili failed (`caddyError`). */
export interface SetupDone {
	restart: boolean;
	caddy: 'started' | 'skipped' | 'failed';
	caddyError: string | null;
}

/**
 * Sljedeći korak prijave (200 na `/api/auth/login`): `totp` traži kod iz aplikacije, `enroll` prvi upis TOTP-a
 * (QR iz `uri`, tajna kao tekst i prvi kod). 204 (`null`) znači da je prijava gotova.
 */
export type LoginStep =
	| { step: 'totp'; ticket: string }
	| { step: 'enroll'; ticket: string; secret: string; uri: string };

/** Dodjela uloge: `scope` je `cluster`, `service:<ime>` ili `label:<ključ>=<vrijednost>`; `origin` izravno ili LDAP grupa. */
export interface UserGrant {
	role: string;
	scope: string;
	origin: string;
}

/** Korisnik iz `GET /api/users` (lokalni, breakglass i poznati LDAP korisnici). */
export interface UserView {
	username: string;
	displayName: string | null;
	/** local | ldap */
	source: string;
	groups: string[];
	grants: UserGrant[];
	mfa: boolean;
	lastLogin: string | null;
	disabled: boolean;
	hasSshKey: boolean;
}

/** SSH ključ korisnika za nodeove (javni ključ s komentarom `spaas-user:<korisnik>`); null kad ga nema. */
export interface SshKeyView {
	key: string | null;
	fingerprint: string | null;
	/** tko je ključ zadnji postavio (autor commita) */
	setBy?: string | null;
	/** LDAP korisnik: ključ ne ide na nodeove dok periodička LDAP sinkronizacija nije uključena */
	ldapSyncOff?: boolean;
}

/** Promjena SSH ključa: commit (izvor gui) i posao upisa na nodeove (null kad korisnik nema `node.manage`). */
export interface SshKeyChange {
	commit: string;
	fingerprint?: string | null;
	jobId: string | null;
}

/** Uloga iz `GET /api/rbac` (za imena uloga). */
export interface RoleView {
	id: string;
	name: string;
	perms: string[];
	builtin: boolean;
	locked: boolean;
}

/** Pravo iz kataloga (`GET /api/rbac`): skupina u matrici (Servisi, Infrastruktura, Klaster) i opis. */
export interface PermView {
	id: string;
	group: string;
	label: string;
}

/** `GET /api/rbac`: `head` ide kao `expectedHead` pri spremanju uloga. */
export interface RbacView {
	head: string;
	roles: RoleView[];
	perms: PermView[];
}

/** `GET /api/rbac/raw`: tekst `rbac.yml` (null kad ga nema) i razlog zašto nije ispravan (null kad jest). */
export interface RbacRaw {
	head: string;
	yaml: string | null;
	invalid: string | null;
}

/** Izmjena `rbac.yml` (uloge, dodjele, LDAP): commit, ili HEAD kad se ništa nije promijenilo. */
export interface CommitResult {
	commit: string;
}

/** Mapiranje LDAP grupe na ulogu; `scope` je tekst (`cluster`, `service:x`, `label:tim=y`). */
export interface LdapGroupMapping {
	group: string;
	role: string;
	scope: string;
}

/** LDAP postavke iz `rbac.yml` (bind lozinka nikad nije ovdje): veza na postojeći vanjski LDAP ili AD. */
export interface LdapSettings {
	enabled: boolean;
	url: string | null;
	startTls: boolean;
	bindDn: string | null;
	userBase: string | null;
	userFilter: string | null;
	uidAttr: string | null;
	mailAttr: string | null;
	nameAttr: string | null;
	groupBase: string | null;
	memberAttr: string | null;
	/** 15, 60 ili 0 (samo pri prijavi) */
	syncMinutes: number | null;
	caCertPem: string | null;
	groups: LdapGroupMapping[];
}

/** `GET /api/ldap`: `hasPassword` kaže samo je li bind lozinka spremljena. */
export interface LdapView {
	head: string;
	settings: LdapSettings;
	hasPassword: boolean;
	lastSync: string | null;
	lastError: string | null;
}

/** `POST /api/ldap/test-user`: korisnik iz LDAP-a i dodjele koje bi dobio (bez prijave). */
export interface LdapTestUser {
	dn: string;
	username: string;
	displayName: string | null;
	groups: string[];
	grants: UserGrant[];
}

/** Red audit loga. */
export interface AuditEntry {
	id: number;
	ts: string;
	username: string;
	action: string;
	object: string | null;
	detail: string | null;
	ip: string | null;
}

/** Stranica audit loga; `next` je `before` za sljedeću (stariju) stranicu, null kad je kraj. */
export interface AuditPage {
	entries: AuditEntry[];
	next: number | null;
}

export interface AuditQuery {
	user?: string;
	action?: string;
	q?: string;
	before?: number | null;
	limit?: number;
}

export interface ContainerInfo {
	name: string;
	image: string;
	/** strategija iz labele spaas.backup */
	backup: string;
	/** strategija prepoznata po imageu i volumenima */
	detected?: string;
	/** deploy.resources.limits iz composea; null kad ih nema ili se ne mogu pročitati */
	cpus?: number | null;
	memoryMb?: number | null;
}

export interface ServiceSummary {
	name: string;
	node: string;
	domain: string | null;
	/** not-applied: „Samo commitaj“, commitano a nije primijenjeno */
	state: 'ok' | 'drift' | 'apply-failed' | 'not-applied';
	containers: ContainerInfo[];
	/**
	 * pažnja servisa s vrstom (backup-*, verify-*, maintenance-failed, install-failed, upgrade-interrupted,
	 * upgrade-failed, pg-major-unresolved, kept-dir, move-interrupted, move-failed), težinom i tekstom
	 */
	attention?: Issue[];
	/** kontejner izložen preko Caddyja; null za interni servis */
	exposed?: string | null;
	adoption?: 'managed' | 'unmanaged' | 'converting';
	/** način backupa iz app.yml; null = zadani */
	backupMode?: string | null;
	backupState?: 'ok' | 'running' | 'failed' | 'none';
	/** postotak dok backup traje; null kad nije poznat */
	backupProgress?: number | null;
	/** kontejneri koji rade, iz pozadinske predmemorije (bez SSH-a u zahtjevu); null dok nije poznato */
	running?: { up: number; total: number } | null;
	/** najnovija verzija iz predmemorije tagova registryja; null kad je nema */
	upgrade?: UpgradeHint | null;
	/** razlog zauzeća dugotrajnim poslom (npr. „nadogradnja u tijeku“); null kad je slobodan */
	busy?: string | null;
	/** oznake iz app.yml; tim je `labels.tim` */
	labels?: Record<string, string> | null;
}

export type UpgradeKind = 'PATCH' | 'MINOR' | 'MAJOR';

/** Najnovija dostupna verzija servisa (glavni kontejner prvi). */
export interface UpgradeHint {
	container: string;
	tag: string;
	kind: UpgradeKind;
}

export interface UpgradeCandidate {
	tag: string;
	kind: UpgradeKind;
}

/** Noviji tagovi kontejnera, samo iz predmemorije kontrolera. */
export interface ContainerUpgradeOptions {
	container: string;
	image: string;
	/** null kad je image zakucan digestom ili se ne može pročitati */
	currentTag: string | null;
	/** uzlazno, najnoviji zadnji */
	newer: UpgradeCandidate[];
	/** zadnja greška registryja (tagovi su tada zadnji poznati) */
	error: string | null;
	/** zadnji uspjeli dohvat tagova; null dok ga nije bilo */
	checkedAt: string | null;
	postgres: boolean;
}

export interface UpgradeOptions {
	containers: ContainerUpgradeOptions[];
	/** ručno osvježavanje je u tijeku (dohvat ide u pozadini) */
	refreshing: boolean;
}

/**
 * Šifrirana datoteka u repou (Postavke → Tajne). Vrijednost se nikad ne vraća. `kind` i `usedWhere` su kodovi
 * (prijevod `tajne.vrsta.*` i `tajne.koristi.*`); `stanzas !== expected` znači da datoteku treba ponovno šifrirati.
 */
export interface SecretFile {
	path: string;
	kind: string;
	usedWhere: string;
	stanzas: number;
	expected: number;
	/** dešifrira li je trenutni ključ klastera */
	decryptable: boolean;
	/** false: popis primatelja se promijenio od zadnjeg ponovnog šifriranja (marker), pa ni broj stanza ne jamči ništa */
	current?: boolean;
}

/** age primatelj iz `cluster/recipients.txt` (javni ključ, nije tajna). */
export interface SecretRecipient {
	label: string;
	recipient: string;
	kind: 'CLUSTER' | 'RECOVERY';
}

/**
 * `CURRENT`: sve je ponovno šifrirano za točno ove primatelje; `STALE`: popis se od tada promijenio; `UNKNOWN`: repo
 * još nije ponovno šifriran (odlučuje broj stanza).
 */
export type RecipientsState = 'CURRENT' | 'STALE' | 'UNKNOWN';

export interface SecretsOverview {
	files: SecretFile[];
	recipients: SecretRecipient[];
	/** ime klastera (potvrda rotacije ključa) */
	cluster?: string;
	recipientsState?: RecipientsState;
	/** posao rotacije ključa klastera koji upravo traje; null kad ga nema */
	rotationJob?: string | null;
}

/** Commit ponovnog šifriranja i posao koji osvježava kopije env.age na nodeovima. */
export interface Reencrypted {
	commit: string;
	nodesJobId: string | null;
	/** .age datoteke koje nisu poznata vrsta tajne, a kontroler ih ne čita: ostale su kakve jesu */
	skipped?: string[];
}

/** Registry za Postavke: lozinka se nikad ne vraća. */
export interface RegistryView {
	host: string;
	insecure: boolean;
	hasCredentials: boolean;
}

/**
 * Prazna lozinka zadržava postojeću; prazni korisnik i lozinka ostavljaju vjerodajnice kakve jesu. Uz `insecure`
 * vjerodajnica ne smije biti (422 REGISTRY_INSECURE_CREDENTIALS).
 */
export interface RegistryRequest {
	username: string;
	password: string;
	insecure: boolean;
}

/** Stanje kontejnera na nodeu (docker compose ps). */
export interface ContainerState {
	name: string;
	service: string;
	state: string;
	health: string;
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
	/** L4 rute servisa (TCP/UDP kroz Caddy) */
	l4?: L4Entry[] | null;
}

export type L4Tls = 'none' | 'terminate' | 'passthrough';

/** `app.yml l4:` zapis; `hostPort` dodjeljuje kontroler (servis na ne-edge nodeu) */
export interface L4Entry {
	port: number;
	protocol: 'tcp' | 'udp';
	container: string;
	containerPort: number;
	tls: L4Tls;
	sni: string | null;
	hostPort?: number | null;
}

/** Bez `adoption` servis je `managed`. */
export interface Adoption {
	state: 'unmanaged' | 'converting' | 'managed';
	sourceDir: string;
	project: string;
	composeFiles: string[];
	originalPorts: string[];
}

export interface NodeOs {
	id: string | null;
	version: string | null;
	/** rhel | debian */
	family: string | null;
}

export interface NodeHw {
	cores: number | null;
	memMb: number | null;
	diskGb: number | null;
}

/** Zadnja provjera ažuriranja OS-a (iz baze kontrolera). */
export interface NodeUpdates {
	available: number;
	security: number;
	rebootRequired: boolean;
	checkedAt: string | null;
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
	sshPort?: number;
	sshUser?: string | null;
	wgIp?: string | null;
	labels?: Record<string, string> | null;
	/** profili noda bez base (i bez edge, koji edge node dobiva sam) */
	profiles?: string[] | null;
	extraPackages?: string[] | null;
	hook?: string | null;
	os?: NodeOs | null;
	hw?: NodeHw | null;
	dockerVersion?: string | null;
	/** spaas: node iz čarobnjaka; adopted ili null: preuzeti server */
	origin?: string | null;
	/** running | failed | null (pripremljen) */
	provisioning?: string | null;
	provisioningStep?: string | null;
	/** prozor za restart, npr. "Sun 03:00-05:00" (UTC) */
	updateWindow?: string | null;
	/** javni SSH ključ backupa noda (SFTP cilj) */
	backupSshKey?: string | null;
	/** in-sync | drift | script-pending | unknown */
	profileState?: string | null;
	updates?: NodeUpdates | null;
	/** false: node ne prima nove servise (cordon); nepoznato znači da prima */
	schedulable?: boolean;
	/** operacija koja trenutno drži node (npr. "restart noda"); null kad je slobodan */
	busy?: string | null;
	/** način rada: ssh (kontroler čita metrike SSH-om) ili agent (kolektor šalje preko wg0); bez polja ssh */
	mode?: NodeMode;
	/** zadnji push agenta (ISO-8601, od pokretanja kontrolera); null bez njega */
	agentLastPush?: string | null;
}

/** Načini rada noda (`NodeConfig.Mode`); oznake su u katalogu pod `nacinRada.<način>`. */
export const NODE_MODES = ['ssh', 'agent'] as const;
export type NodeMode = (typeof NODE_MODES)[number];

/** Upozorenje promjene načina rada (npr. `AGENT_PORT_PUBLIC`); poruka poslužitelja je hrvatska. */
export interface CodedWarning {
	code: string;
	message: string;
}

/** `PUT /api/nodes/{n}/mode`: commit (HEAD kad se ništa nije promijenilo) i posao koji način primijeni na nodeu. */
export interface NodeModeResult {
	commit: string;
	jobId: string;
	warnings: CodedWarning[];
}

export interface AddNodeRequest {
	name: string;
	address: string;
	port: number;
	user: string;
	hostKey: string;
	basePath: string;
	labels?: Record<string, string> | null;
	/** existing (zadano): već pripremljen server; provision: čarobnjak za novi node */
	mode?: 'existing' | 'provision';
	/** jednokratna lozinka za root; samo u ovom zahtjevu */
	password?: string | null;
	profiles?: string[];
	extraPackages?: string[];
	hook?: string | null;
	/** način rada novog noda (samo `provision`); zadano ssh */
	nodeMode?: NodeMode;
}

/** Probe noda; uz potvrđeni otisak i pristup, distribucija i hardver. */
export interface NodeProbe {
	fingerprint: string;
	access?: boolean;
	accessError?: string;
	os?: string;
	version?: string;
	family?: string;
	supported?: boolean;
	message?: string;
	cpu?: number;
	memMb?: number;
	diskGb?: number;
	dockerVersion?: string;
}

export interface PreviewRequest {
	name: string;
	profiles: string[];
	extraPackages: string[];
	hook: string | null;
	family: string | null;
	port: number;
	basePath: string;
}

export interface Issue {
	kind: string;
	/** info | warn | error */
	severity: string;
	message: string;
}

export interface Handshakes {
	/** node → sekunde od zadnjeg handshakea; null: nikad */
	ages: Record<string, number | null>;
	error: string | null;
}

export interface ProfileInfo {
	name: string;
	builtin: boolean;
	inRepo: boolean;
	description: string | null;
	usedBy: string[];
}

export interface DriftItem {
	step: string;
	item: string;
	want: string | null;
	have: string | null;
	skipped: boolean;
	accepted: boolean;
}

export interface ProfileStatus {
	state: string;
	inSync: boolean | null;
	scriptPending: boolean;
	checkedAt: string | null;
	items: DriftItem[];
	error: string | null;
}

export interface NodeProfilesRequest {
	profiles: string[];
	extraPackages: string[];
	hook: string | null;
}

export interface SecurityCheck {
	id: string;
	ok: boolean;
	detail: string | null;
}

export interface Jail {
	name: string;
	banned: string[];
}

export interface Fail2banConfig {
	path: string;
	exists: boolean;
	content: string | null;
}

export interface PackageUpdate {
	name: string;
	current: string | null;
	available: string;
	security: boolean;
}

export interface OsUpdateStatus {
	node: string;
	available: number;
	security: number;
	rebootRequired: boolean;
	kernel: string | null;
	lastBoot: string | null;
	repos: string[];
	checkedAt: string | null;
	packages: PackageUpdate[];
	dockerHeld: boolean;
}

export interface OsUpdatesView {
	status: OsUpdateStatus | null;
	error: string | null;
	errorAt: string | null;
	plannedReboot: { state: string; windowStart: string | null; windowEnd: string | null; message: string | null } | null;
}

export type RebootPolicy = 'if-needed' | 'never' | 'window';

export interface UpdateRequest {
	backup: boolean | null;
	reboot: RebootPolicy | null;
	dockerRestart: boolean | null;
}

export interface RollingRequest extends UpdateRequest {
	nodes: string[];
	parallel: 1 | 2 | 4;
}

/** vanjska ruta kroz Caddy (routes/<ime>.yml); hash basic autha se ne šalje */
export interface RouteView {
	name: string;
	/** null za L4 rutu */
	domain: string | null;
	upstream: string;
	tlsSkipVerify: boolean;
	via: 'direct' | 'wg';
	peer: string | null;
	headers: Record<string, string> | null;
	basicAuthUser: string | null;
	allowPrivate: boolean;
	/** blok rute u Caddyfileu; null kad ruta ima neispravna polja */
	snippet: string | null;
	/** zašto ruta nije u Caddyfileu; null kad jest */
	excluded: string | null;
	/** adresa imena hosta provjerena na edgeu pri spremanju (Caddy ide na nju) */
	resolved?: string | null;
	/** null ili 'http': HTTP ruta; 'tcp'/'udp': L4 ruta (bez domene, port na edgeu `listen`) */
	kind?: 'http' | 'tcp' | 'udp' | null;
	listen?: number | null;
	tls?: L4Tls | null;
	sni?: string | null;
}

/** L4 slušatelj u Caddyfileu: `key` 636/tcp, `owner` route:<ime> ili <servis>/<i> */
export interface L4View {
	key: string;
	owner: string;
	tls: L4Tls;
	sni: string | null;
}

/** image Caddyja na edgeu: bez `upToDate` L4 rute se ne primjenjuju dok se Caddy ne nadogradi */
export interface CaddyImageStatus {
	current: string | null;
	wanted: string;
	upToDate: boolean;
	/** trenutni image ima L4 modul (spaas Caddy 0.5.0 ili noviji: spaas/caddy ili <registry>/spaas-caddy), pa L4 rute rade i bez nadogradnje */
	l4?: boolean;
}

/** WireGuard peer izvan klastera; privatni ključ nikad nije na kontroleru */
export interface PeerView {
	name: string;
	publicKey: string;
	ip: string;
	subnets: string[];
	endpoint: string | null;
	keepalive: number | null;
	/** sekunde od zadnjeg handshakea s edgeom; null: nije ga bilo */
	handshakeAge: number | null;
	usedBy: string[];
	allowPublic?: boolean;
}

export interface RoutesOverview {
	head: string | null;
	baseDomain: string | null;
	edgeNode: string | null;
	routes: RouteView[];
	peers: PeerView[];
	/** edge se nije mogao pročitati za handshake */
	handshakeError: string | null;
	l4?: L4View[];
	caddyImage?: CaddyImageStatus | null;
	/** politika vatrozida edgea: deny (L4 portovi idu u firewallAllow), allow ili deferred */
	edgeFirewallPolicy?: 'deny' | 'allow' | 'deferred' | null;
	/** servis → zašto njegovi L4 zapisi (ili dio njih) nisu u Caddyfileu */
	l4Excluded?: Record<string, string>;
	/** gateway koristi korisnikov Caddy: bez L4 ruta i nadogradnje imagea */
	externalCaddy?: boolean;
}

export interface RouteRequest {
	/** HTTP: domena; L4: null */
	domain: string | null;
	upstream: string;
	tlsSkipVerify: boolean;
	via: 'direct' | 'wg';
	peer: string | null;
	headers: Record<string, string> | null;
	/** password null zadržava postojeći hash za istog korisnika */
	basicAuth: { user: string; password: string | null } | null;
	allowPrivate: boolean;
	expectedHead: string | null;
	kind?: 'http' | 'tcp' | 'udp';
	listen?: number | null;
	tls?: L4Tls | null;
	sni?: string | null;
}

/** samo javni ključ; privatni ostaje u pregledniku */
export interface PeerRequest {
	publicKey: string;
	subnets: string[];
	endpoint: string | null;
	keepalive: number | null;
	/** javne podmreže iza peera samo izričito */
	allowPublic: boolean;
	expectedHead: string | null;
}

export interface ExternalPeer {
	name: string;
	publicKey: string;
	ip: string;
	allowedIps: string[];
	endpoint: string | null;
	keepalive: number | null;
	allowPublic?: boolean | null;
}

export interface PeerSaved {
	peer: ExternalPeer;
	edgePublicKey: string;
	/** javna adresa edgea (Endpoint u wg0.conf uređaja, port 51820) */
	edgeEndpoint: string;
	edgeIp: string;
	commit: string;
	applyError: string | null;
}

export interface RouteSaved {
	commit: string;
	applied: boolean;
	applyError: string | null;
	/** npr. rekreacija Caddyja zbog novog skupa L4 portova, odgođen vatrozid edgea, port zauzet na edgeu */
	warnings?: string[];
}

/** može li se ručni Caddy blok pretvoriti u rutu ili domenu servisa */
export interface CaddyConversion {
	ok: boolean;
	/** zašto ne (složen blok, više adresa, …) */
	reason: string | null;
	domain: string | null;
	upstream: string | null;
	/** linije koje spaas ruta ne generira i nestaju (encode, header) */
	dropped: string[];
	/** servisi čiji je izloženi kontejner upravo upstream bloka */
	services: string[];
}

export type CaddyBlockKind = 'GLOBAL' | 'SNIPPET' | 'SITE' | 'IMPORT' | 'COMMENT' | 'OTHER';

/** blok ručnog dijela Caddyfilea; linije su 1-based unutar ručnog dijela */
export interface CaddyBlock {
	index: number;
	kind: CaddyBlockKind;
	addresses: string[];
	text: string;
	startLine: number;
	endLine: number;
	conversion: CaddyConversion;
	/** sha256 teksta bloka; spremanje i pretvaranje ga šalju natrag (409 BLOCK_CHANGED ako blok više nije taj) */
	sha256: string;
}

/** Postavke → Caddy: ručni dio (ispod `# --- ručno ---`), generirani dio samo za čitanje, caddy/conf datoteke */
export interface CaddyManual {
	head: string;
	text: string;
	blocks: CaddyBlock[];
	parseError: string | null;
	generatedPreview: string;
	confFiles: string[];
	lineOffset: number;
}

/** Korisnikov Caddy uz spaas (`caddy.mode: external`); `sites` i `global` su spaasove datoteke iz gita */
export interface ExternalCaddyView {
	enabled: boolean;
	container: string | null;
	sites: string | null;
	global: string | null;
}

/** uvjeti (`snippet`: redak koji korisnik dodaje) i zapreke u klasteru (`subject`: servis, ruta ili domena) */
export interface ExternalCaddyCheck {
	conditions: { id: string; ok: boolean; snippet: string | null }[];
	blockers: { code: string; subject: string | null }[];
	ready: boolean;
}

export interface CaddyConvertRequest {
	to: 'route' | 'service';
	name?: string | null;
	service?: string | null;
	via?: string | null;
	peer?: string | null;
	allowPrivate: boolean;
	expectedHead: string;
	/** potvrda da linije koje spaas ruta ne generira (`conversion.dropped`) nestaju; bez nje 422 */
	acceptDropped: boolean;
	/** `sha256` bloka koji se pretvara */
	expectedBlock: string;
}

/** samo HTTP kod ili vrsta greške (dns, connect, timeout, tls, no-response, edge, error, udp); TCP: `open` */
export interface ProbeResult {
	httpCode: number | null;
	error: string | null;
	open?: boolean | null;
}

/** webhook za push u repo; tajna se vraća samo pri stvaranju ili zamjeni */
export interface WebhookDelivery {
	at: string;
	/** accepted | coalesced (prihvaćene), rejected (odbijena) */
	result: string;
}

export interface WebhookStatus {
	enabled: boolean;
	/** tajna postoji, ali webhook ne radi (npr. ne može se dešifrirati) */
	error: string | null;
	lastAccepted: WebhookDelivery | null;
	lastRejected: WebhookDelivery | null;
}

export interface ClusterKey {
	name: string;
	key: string;
	type: string;
	bits: number | null;
	control: boolean;
}

export interface KeyChange {
	commit: string;
	jobId?: string;
	warnings?: string[];
}

export interface FirewallPort {
	port: number;
	portEnd: number;
	proto: string;
	sources: string[];
	ssh: boolean;
	stopped: boolean;
}

export interface HardeningStep {
	id: string;
	title: string;
	/** todo | done | skipped | running */
	state: string;
	risks: string[];
	requires: string[];
	skippable: boolean;
	ready: boolean;
	blockedBy: string | null;
	backup: string | null;
	detail: string | null;
	updatedAt: string | null;
	audit: FirewallPort[] | null;
	auditWarnings: string[] | null;
	allowed: string[] | null;
}

export interface HardeningView {
	node: string;
	steps: HardeningStep[];
}

export interface HardeningRequest {
	confirm: boolean;
	ports?: string[];
	confirmSelinux?: boolean;
	confirmDockerRestart?: boolean;
	confirmRuntimeToPermanent?: boolean;
}

export interface JobRef {
	jobId: string;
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

/** Obrisani servis čija se završna snimka čuva do `keepUntil` (uključivo); `purgeable` kad je čuvanje isteklo. */
export interface DeletedService {
	service: string;
	node: string;
	repository: string | null;
	finalTs: string;
	keepUntil: string;
	purgeable: boolean;
}

/** DNS provider za wildcard certifikat; varijable (`envKeys`) idu samo u `.env` Caddyja na edgeu */
export interface DnsProvider {
	id: string;
	caddyName: string;
	envKeys: string[];
	/** prvi tag spaas Caddyja s pluginom; null: svaki */
	since: string | null;
}

/** Postavke → Klaster (`GET /api/cluster/settings`); vrijednosti DNS providera nikad ne dolaze */
export interface ClusterSettingsView {
	head: string;
	name: string;
	baseDomain: string;
	acmeEmail: string;
	tlsMode: string;
	dnsProvider: string | null;
	/** sve varijable providera postoje u .env Caddyja; null: edge nije dostupan */
	dnsTokenSet: boolean | null;
	defaultLanguage: string;
	network: string;
	runtime: string;
	nodes: { node: string; dockerVersion: string | null }[];
	git: { url: string | null; head: string; syncedAt: string | null; error: string | null };
	dnsProviders: DnsProvider[];
	caddyImage: string | null;
	/** javni ključ kontrolera: deploy key s pravom pisanja na novom remoteu */
	deployKey: string | null;
}

/** Prijelaz mreže u tijeku (`networkMigration` u cluster.yml) */
export interface NetworkMigration {
	from: string;
	to: string;
	pending: string[];
	done: string[];
	failedNode?: string | null;
	error?: string | null;
	startedBy: string;
	startedAt: string;
}

/** Postavke → Klaster → Mreža (`GET /api/cluster/network`) */
/** Postavke → Klaster → Verzija spaasa: noviji tagovi izdanja, samo iz predmemorije */
export interface SelfUpgradeOptions {
	current: string;
	/** SPAAS_CONTROLLER_IMAGE; null kad kontroler nije instaliran kroz install.sh */
	image: string | null;
	tags: string[];
	checkedAt: string | null;
	error: string | null;
	refreshing: boolean;
}

/** zapis zadnje nadogradnje spaasa (self-upgrade.json) */
export interface SelfUpgradeMarker {
	id: string;
	from: string;
	to: string;
	fromImage?: string;
	toImage?: string;
	status: 'pending' | 'done' | 'rolled-back' | 'failed';
	startedAt?: string;
	finishedAt?: string;
	reason?: string;
	backupDir?: string;
	formatReverted?: boolean;
	rollbackReady?: boolean;
}

export interface SelfUpgradeOverview {
	current: string;
	options: SelfUpgradeOptions;
	marker: SelfUpgradeMarker | null;
	head: string;
}

export interface SelfUpgradePlan {
	from: string;
	to: string;
	fromImage: string | null;
	toImage: string | null;
	head: string;
	steps: string[];
	blockers: { code: string; message: string }[];
}

export interface NetworkStatus {
	head: string;
	network: string;
	migration: NetworkMigration | null;
	/** posao prebacivanja koji upravo radi */
	jobId: string | null;
}

/** nalaz provjere prije prebacivanja; `node` null za nalaz klastera */
export interface NetworkProblem {
	code: string;
	node: string | null;
	message: string;
}

export interface NetworkPreflight {
	blockers: NetworkProblem[];
	/** rizici koje admin mora izričito prihvatiti (npr. FIREWALL_DEFERRED) */
	warnings: NetworkProblem[];
	/** servisi po nodeu kojima se compose prepisuje (kratki prekid izloženog kontejnera) */
	plan: { node: string; services: string[] }[];
}

export interface ClusterSettingsRequest {
	expectedHead: string;
	baseDomain: string;
	acmeEmail: string;
	defaultLanguage: string;
}

export interface ClusterSettingsWarning {
	code: string;
	message: string;
	count: number | null;
}

export interface ClusterSettingsSaved {
	commit: string;
	warnings: ClusterSettingsWarning[];
	/** Caddy nije primijenjen (watcher ponavlja) */
	applyError: string | null;
	notes: string[];
}

export interface DnsSettingsRequest {
	expectedHead: string;
	provider: string;
	values: Record<string, string>;
}

/** host ključ i stanje novog git remotea; ništa se ne sprema */
export interface RemoteProbe {
	hostKey: string | null;
	fingerprint: string | null;
	reachable: boolean;
	empty: boolean;
	containsHead: boolean;
	/** main remotea je predak trenutnog commita: kontroler gura fast-forward */
	behind: boolean;
	error: string | null;
}

export interface RemoteChangeRequest {
	url: string;
	hostKey: string | null;
	expectedHead: string;
}

export interface BackupTarget {
	type: string | null;
	url: string;
	defaults: Keep;
	/** cilj je u istom klasteru, pa nije offsite */
	offsiteInCluster: boolean;
	/** potvrđeni javni host ključ SFTP cilja (iz probe) */
	sftpHostKey?: string | null;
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
	/** schedule | manual | final | safety | verify | upgrade | move; null za starije manifeste i neuspjele pokušaje */
	reason?: string | null;
	/** online | app-stop | full-stop */
	mode?: string | null;
	/** kontejner → image s tagom iz composea u trenutku snimke; prazno kod starijih snimki */
	images?: Record<string, string>;
}

/** running dok backup traje (i kad ga je pokrenuo cron); percent null kad napredak nije poznat */
export interface BackupRunState {
	state: 'ok' | 'running' | 'failed' | 'none';
	percent: number | null;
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
	state?: BackupRunState;
}

export interface BackupIssue {
	/** backup-failed | backup-late | install-failed | maintenance-failed | verify-failed | verify-skipped */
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

/** Pregled „Vrati na stanje prije“ (GET /api/history/{id}/rollback), kao upgrade/RollbackPlan. */
export interface RollbackPlan extends RestorePlanView {
	commit: string;
	service: string;
	snapshotTs: string;
	/** restore: vraćanje snimke; kept-dir: stari direktorij podataka nakon nove glavne verzije Postgresa */
	method: 'restore' | 'kept-dir';
	/** kasniji commitovi servisa (najnoviji prvi) koje povratak poništava */
	laterCommits: CommitInfo[];
}

/** Ciljni node premještanja (GET /api/services/{n}/move), kao change/ServiceMove.Candidate. */
export interface MoveCandidate {
	node: string;
	/** slobodni RAM u MB, null kad nije poznat */
	availableMb: number | null;
	/** zbroj memorijskih limita servisa koji su već na nodeu */
	reservedMb: number;
	totalMb: number | null;
	/** limiti servisa stanu u slobodni (ili nerezervirani) RAM */
	fits: boolean;
	/** LOW_RAM i NODE_CORDONED samo upozoravaju; ostali kodovi (npr. EDGE_SERVICES_DISABLED) priječe premještanje */
	warnings: Violation[];
}

/** Pregled premještanja servisa na drugi node. */
export interface MoveOptions {
	/** veličina _data na izvoru, null kad nije pročitana (tada note) */
	dataBytes: number | null;
	downtimeSeconds: number | null;
	candidates: MoveCandidate[];
	note: string | null;
	/** priječe svako premještanje (npr. BACKUP_READER_MISSING, MOVE_NEEDS_OFFSITE) */
	problems: Violation[];
	/** što ciljni node treba (vjerodajnice za čitanje i pisanje) */
	requirements: string[];
	/** pažnja premještanja; move-interrupted/move-failed se odbacuju s „Pregledano“, move-commit-unknown ne */
	attention: Issue[];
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
	/** strojni ishod posla (npr. LDAP_SYNC_THRESHOLD, LDAP_SYNC_EMPTY) ili null */
	code?: string | null;
}

export interface ActionResult {
	ok: boolean;
	output: string;
}

/**
 * Za tajne je `value` u odgovoru uvijek null; u zahtjevu null znači "zadrži staru vrijednost". `secret` je ručna
 * oznaka. `comment`: redovi komentara prije varijable; vrijednosti tajni u njima dolaze maskirane (`#KLJUČ=••••`).
 */
export interface EnvEntry {
	key: string;
	value: string | null;
	secret: boolean;
	comment?: string | null;
}

/**
 * Redak kartice Pristup: korisnik s pristupom servisu iz bilo kojeg izvora. `source` je `local` ili `ldap` (null za
 * ime koje kontroler još ne zna), `origin` `izravno`, `LDAP <grupa>` ili `app.yml`.
 */
/** Zahtjev za certifikat (labele `spaas.tls.*`) i stanje isporuke; nikad ključ ni sadržaj certifikata. */
export interface TlsCert {
	container: string;
	names: string[];
	format: string;
	node: string | null;
	issuer: string | null;
	notAfter: string | null;
	deliveredAt: string | null;
	error: string | null;
	reloadError: string | null;
}

export interface AccessRow {
	user: string;
	source: 'local' | 'ldap' | null;
	role: string;
	roleName: string;
	scope: string;
	origin: string;
}

/** Izbor za dodjelu na servis: aktivni korisnici i uloge koje dodjeljivač smije dati. */
export interface AccessOptions {
	users: { username: string; displayName: string | null; source: 'local' | 'ldap' }[];
	roles: { id: string; name: string }[];
}

/** Zadnja promjena vrijednosti ključa .env-a (nikad vrijednost). */
export interface EnvKeyChange {
	time: string;
	author: string;
}

export interface ServiceDetail {
	spec: ServiceSpec;
	compose: string;
	env: EnvEntry[];
	head: string;
	/** izvorne compose datoteke preuzetog servisa (ime → sadržaj); prazno za ostale */
	sources?: Record<string, string>;
	/** dio Caddyfilea servisa; null bez rute */
	caddySnippet?: string | null;
	/** putanje u direktoriju servisa (compose.yml, app.yml, .env, _data/<dir>), bez sadržaja */
	diskTree?: string[];
	/** zadnji pokušaj backupa; null dok ga nije bilo */
	lastBackup?: LastBackup | null;
	/** razlika gita i noda; null kad je usklađeno */
	drift?: { diff: string; files?: string[]; acceptBlocked?: string | null } | null;
	/** app.yml iz gita, za prikaz samo za čitanje */
	appYml?: string | null;
	/** komentari iza zadnje varijable .env-a (maskirani kao `comment`) */
	envFooter?: string | null;
	/** commit spremljen sa „Samo commitaj“ koji još nije primijenjen; null kad ga nema */
	unappliedCommit?: string | null;
	/** razlog zauzeća servisa (npr. „nadogradnja u tijeku“); spremanje se tada odbija s 409 SERVICE_BUSY */
	busy?: string | null;
	/** posao nadogradnje koji upravo radi; null kad ga nema */
	activeJob?: { id: string; title: string } | null;
	/**
	 * zadnja nadogradnja iz `upgrade_run`: `aborted` (ništa nije promijenjeno), `failed` (povratak nije uspio),
	 * `rolled-back`, `ok`, …; null kad je nije bilo
	 */
	lastUpgrade?: { job: string; state: string } | null;
}

/** Tijelo pregleda i pokretanja nadogradnje; `backupBefore` je zadano true. */
export interface UpgradeRequest {
	container: string;
	tag: string;
	backupBefore: boolean;
	/** samo za pokretanje: HEAD repoa koji je korisnik vidio (409 kad se pomaknuo) */
	expectedHead?: string;
}

/**
 * Pregled nadogradnje s kontrolera (ništa nije promijenjeno). Koraci i diff se nikad ne računaju u pregledniku.
 * `warnings`: PG_MAJOR, SERVICE_NOT_IN_SYNC, BACKUP_RUNNING, DOWNGRADE, NO_BACKUP.
 */
export interface UpgradePlan {
	service: string;
	container: string;
	fromImage: string;
	toImage: string;
	backupBefore: boolean;
	/** Postgres nova glavna verzija: backup je obavezan */
	backupForced: boolean;
	pgMajor: boolean;
	steps: string[];
	composeDiff: string;
	warnings: Violation[];
	/** procjena zastoja u minutama; null kad je zastoj kratak ili nepoznat */
	downtimeMinutes: number | null;
}

export interface LastBackup {
	/** ok | failed */
	status: string;
	error: string | null;
	ts: string | null;
}

export interface SaveRequest {
	spec: ServiceSpec;
	compose: string;
	/** null zadržava cijeli stari .env */
	env: EnvEntry[] | null;
	/** komentari na kraju .env-a; vrijedi samo uz `env` */
	envFooter?: string | null;
	message: string;
	apply: boolean;
	expectedHead: string | null;
	/** true za novi servis: kontroler odbija spremanje ako servis već postoji */
	create?: boolean;
}

/** Kartica Postavke: uvijek s primjenom; `limits` samo za kontejnere čiji se limit mijenja. */
export interface SettingsRequest {
	/** samo kad se mijenja; prazan tekst uklanja domenu */
	domain?: string;
	/** null: izloženi kontejner ostaje kakav jest (interni servis ga nema) */
	expose: { container: string; port: number } | null;
	limits: Record<string, { cpus: number; memoryMb: number }>;
	expectedHead: string;
	/** samo kad se mijenjaju; prazan popis uklanja L4 rute */
	l4?: L4Entry[];
	/** samo kad se mijenja; prazan tekst uklanja tim (`labels.tim`) */
	team?: string;
}

export interface SaveResponse {
	commit: string;
	applied: boolean;
	applyError: string | null;
	/** upozorenja koja nisu spriječila spremanje (npr. DNS vlastite domene) */
	warnings?: Violation[];
}

/** GET /api/dns/check: pokazuju li A/AAAA zapisi domene na edge node. */
export interface DnsCheck {
	domain: string;
	addresses: string[];
	edgeAddresses: string[];
	pointsToEdge: boolean;
	/** zašto adresa nema (ime ne postoji, resolver nije odgovorio) */
	error: string | null;
}

export interface CommitInfo {
	id: string;
	shortId: string;
	message: string;
	author: string;
	time: string;
	paths: string[];
	/** gui, drift, job ili push (commit bez traileru) */
	source: string;
	/** servis čije su datoteke promijenjene; null ako nijedan ili više njih */
	service: string | null;
	/** snimka napravljena prije ove promjene (trailer Spaas-Backup); null kad je nema */
	backupTs?: string | null;
	/** nadogradnja kontejnera (trailer Spaas-Upgrade); null kad nije nadogradnja */
	upgrade?: { container: string; from: string; to: string; pgMajor: boolean } | null;
}

export interface RunningJob {
	jobId: string;
	title: string;
	startedAt: string;
}

export interface Timeline {
	commits: CommitInfo[];
	running: RunningJob[];
}

/**
 * Ishod prihvaćanja drifta: `commit` (Caddy: null kad ništa nije commitano), a za Caddy i greška primjene nakon
 * commita i upozorenja spremanja.
 */
export interface DriftAccepted {
	commit: string | null;
	applyError?: string;
	warnings?: string[];
}

/** Vrsta drifta: servis na nodeu, Caddyfile na edgeu ili node prema profilu. */
export type DriftKind = 'service' | 'caddy' | 'node';

export interface Drift {
	kind: DriftKind;
	/** servis (service), edge (caddy) ili node (node) */
	subject: string;
	node: string;
	detectedAt: string;
	/** odjeljci `=== ime ===`; .env samo s ključevima, nikad vrijednostima */
	diff: string;
	/** imena odjeljaka diffa (datoteke ili stavke), za prihvaćanje po datoteci */
	files: string[];
	/** razlog zašto se drift ne može prihvatiti u git; null kad može */
	acceptBlocked: string | null;
	/** odjeljci koji se pojedinačno ne mogu prihvatiti (drift noda: sigurnosne postavke, generirane datoteke) → razlog */
	blocked?: Record<string, string>;
}

export interface ImportResponse {
	compose: string;
	env: EnvEntry[];
	exposedContainer: string | null;
	exposedPort: number | null;
	notes: string[];
}

/** Predložak za čarobnjak (TemplateStore.Info); `error` za neispravan predložak iz repoa. */
export interface TemplateInfo {
	id: string;
	name: string;
	description: string | null;
	minMemoryMb: number;
	exposed: boolean;
	containers: { name: string; image: string; backup: string | null }[];
	builtin: boolean;
	inRepo: boolean;
	error: string | null;
	catalog: string | null;
	version: string | null;
	/** stable | draft (vendorano iz kataloga) */
	status: string | null;
	/** predložak koristi ${domain}: ne može se stvoriti bez „Izloži“ */
	requiresDomain: boolean;
	/** backup hookovi (`pre: …`, `post: …`); izvršavaju se kao root na nodeu */
	backupHooks?: string[];
}

/** GET /api/templates/{id}: predložak s referencama na tajne (nikad generirane vrijednosti). */
export interface TemplateDetail {
	id: string;
	name: string;
	description: string | null;
	expose: { container: string; port: number } | null;
	minMemoryMb: number;
	firstRunWarning: boolean;
	notes: string | null;
}

/**
 * Čarobnjak novog servisa: `template` (id) ili `compose` (pregledani compose iz /api/import, uz `env`).
 * `expose` null: bez rute i domene. `allowDraft`: izričito „koristi nacrt“.
 */
export interface WizardRequest {
	template: string | null;
	compose: string | null;
	env: EnvEntry[] | null;
	name: string;
	node: string;
	domain: string | null;
	expose: { container: string; port: number } | null;
	allowDraft: boolean;
	/** tim (`labels.tim`); prazno ili izostavljeno: bez tima */
	team?: string | null;
	message?: string;
	apply?: boolean;
	expectedHead?: string | null;
}

export interface WizardWarning {
	code: string;
	message: string;
	/** stvaranje će biti odbijeno dok se uzrok ne ukloni */
	blocking: boolean;
}

/** POST /api/services/preview: ništa se ne commita; ključevi .env bez vrijednosti. */
export interface WizardPreview {
	compose: string;
	envKeys: { key: string; secret: boolean }[];
	caddyDiff: string;
	backupSteps: string[];
	installSteps: string[];
	warnings: WizardWarning[];
}

/** POST /api/services: `credentials` (lozinke administratora) su u odgovoru samo jednom. */
export interface WizardCreated {
	commit: string;
	applied: boolean;
	applyError: string | null;
	warnings: Violation[];
	credentials: EnvEntry[];
	notes: string | null;
	firstRunWarning: boolean;
	domain: string | null;
	/** koraci koji nisu izvedeni jer servis nije primijenjen (s razlogom) */
	steps: { name: string; ok: boolean; detail: string }[];
	/** posao nakon instalacije (HTTPS, postInstall, prvi backup); null kad servis nije primijenjen */
	jobId: string | null;
}

/** Unos kataloga predložaka (CatalogService.EntryView). */
export interface CatalogEntry {
	id: string;
	version: string | null;
	/** stable | draft */
	status: string | null;
	name: string | null;
	description: string | null;
	builtin: boolean;
	/** verzija vendorana u repo klastera (.source.yml) */
	installedVersion: string | null;
	/** katalog iz kojeg je vendorana */
	installedFrom: string | null;
	updateAvailable: boolean;
	/** datoteke u repou izmijenjene nakon vendoranja */
	modified: boolean;
	/** vendoran iz istog url/ref, ali iz drugog commita (tag je ponovno pinan) */
	commitMismatch: boolean;
	/** u repou je istoimeni vlastiti predložak (ne prepisuje se) */
	localTemplate: boolean;
	/** zašto se unos ne može koristiti */
	error: string | null;
}

export interface CatalogSourceView {
	name: string;
	url: string;
	ref: string;
	/** sidro povjerenja iz cluster.yml; null dok tag nije prvi put dohvaćen */
	pinnedCommit: string | null;
	/** dohvaćeni commit; null dok katalog nije dohvaćen za ovaj url/ref/pin */
	commit: string | null;
	fetchedAt: string | null;
	error: string | null;
	/** tag se pomaknuo na ovaj commit; prihvaća se izričito (pinCatalog) */
	movedTo: string | null;
	entries: CatalogEntry[];
}

export interface CatalogDiff {
	catalog: string;
	id: string;
	installedVersion: string | null;
	version: string;
	status: string;
	/** HEAD repoa za potvrdu (expectedHead) */
	head: string;
	/** commit kataloga za potvrdu (expectedCatalogCommit) */
	catalogCommit: string;
	/** sha256 datoteka kataloga koje će biti vendorane */
	sha256: Record<string, string>;
	/** predložak je sada iz ovog drugog kataloga: zamjena traži izričitu potvrdu */
	replacesCatalog: string | null;
	diff: string;
	/** backup hookovi predloška (`pre: …`, `post: …`); izvršavaju se kao root na nodeu */
	backupHooks?: string[];
}

export interface VendorRequest {
	allowDraft: boolean;
	expectedHead: string;
	expectedCatalogCommit: string;
	replaceCatalog: boolean;
}

/** Pragovi noda u postocima (1–100); `diskCritical >= disk`, prozor CPU-a u minutama (1–60). */
export interface Thresholds {
	cpu: number;
	mem: number;
	disk: number;
	diskCritical: number;
	cpuWindowMinutes: number;
}

/** SMTP bez lozinke (lozinka je tajna u `secrets/notify.age`). */
export interface NotifyEmail {
	host: string;
	port: number;
	/** starttls | tls | none */
	security: string;
	user: string | null;
	from: string;
	to: string[];
}

/** Obavijesti iz `cluster/monitoring.yml` (ključ `notify` u YAML-u, `notifications` u JSON-u). */
export interface NotifySettings {
	/** error | warn | off */
	minSeverity: string;
	/** vrste koje idu bez obzira na težinu */
	kinds: string[];
	repeatHours: number;
	resolved: boolean;
	email: NotifyEmail | null;
	/** URL webhooka je tajna; ovdje je samo oblik tijela (generic | text) */
	webhook: { format: string } | null;
	allowHosts: string[];
}

export interface MonitoringConfig {
	thresholds: Thresholds;
	/** pragovi po nodeu, spojeni s globalnima */
	nodes: Record<string, Thresholds>;
	notifications: NotifySettings;
}

/** `GET /api/monitoring`: tajne samo kao „postavljeno“ i host webhooka. */
export interface MonitoringView {
	head: string;
	config: MonitoringConfig;
	/** monitoring.yml nije ispravan (prikazane su zadane vrijednosti) */
	error: string | null;
	/** nadjačanja po nodeu kako su zapisana: null polje prati globalni prag */
	overrides?: Record<string, NodeOverride>;
	secrets: {
		smtpPassword: boolean;
		webhookUrl: boolean;
		webhookHost: string | null;
		webhookSecret: boolean;
		/** notify.age se ne može dešifrirati */
		error: string | null;
	};
}

/** Nadjačanje praga noda: null polje nije nadjačano i prati globalni prag. */
export type NodeOverride = { [K in keyof Thresholds]: number | null };

/** Tajne pri spremanju: null zadržava, `""` briše, inače nova vrijednost. */
export interface MonitoringSave {
	config: MonitoringConfig;
	smtpPassword: string | null;
	webhookUrl: string | null;
	webhookSecret: string | null;
	expectedHead: string;
	/** nadjačanja s null poljima (prate globalni prag); kontroler zapisuje samo zadana polja */
	overrides?: Record<string, NodeOverride>;
}

/** Zapis slanja obavijesti (`ts` u sekundama). */
export interface NotifyLogRow {
	id: number;
	ts: number;
	channel: string;
	event: string;
	items: number;
	ok: boolean;
	error: string | null;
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
		readonly errorId: string | null = null,
		/** strojni kod greške (`code` u tijelu odgovora); GUI ga prevodi (`greska.kod.<CODE>`) */
		readonly code: string | null = null
	) {
		super(message);
	}
}

/** 401: sesija ne postoji ili je istekla. */
export class UnauthorizedError extends ApiError {}

/**
 * 403: nedostaje pravo (`code` FORBIDDEN i `perm`), „prikaži kao“ je samo za čitanje (VIEW_AS_READ_ONLY), neispravan
 * rbac.yml (RBAC_INVALID) i slično. Poruka je iz tijela odgovora; nema preusmjeravanja.
 */
export class ForbiddenError extends ApiError {
	constructor(
		message: string,
		code: string | null,
		readonly perm: string | null
	) {
		super(403, message, null, code);
	}
}

/** 429: previše neuspjelih pokušaja prijave; `retryAfter` u sekundama iz zaglavlja Retry-After. */
export class ThrottledError extends ApiError {
	constructor(
		message: string,
		readonly retryAfter: number | null,
		code: string | null = null
	) {
		super(429, message, null, code);
	}
}

/**
 * 409: remote HEAD se pomaknuo od učitavanja, ili je servis zauzet (`code` SERVICE_BUSY, npr. vraćanje) ili node
 * (`code` NODE_BUSY, npr. restart ili ažuriranje noda).
 */
export class ConflictError extends ApiError {
	constructor(
		message: string,
		readonly currentHead: string | null,
		code: string | null = null
	) {
		super(409, message, null, code);
	}

	get busy(): boolean {
		return this.code === 'SERVICE_BUSY' || this.code === 'NODE_BUSY';
	}
}

/** 422: popis kršenja pravila ili jedna poruka greške. */
export class ValidationError extends ApiError {
	constructor(
		message: string,
		readonly violations: Violation[],
		code: string | null = null
	) {
		super(422, message, null, code);
	}
}

/**
 * Poruka za grešku poziva: nedostupan kontroler (fetch baca) ili odgovor s greškom. Poznati kod greške prevodi se na
 * jezik sučelja, a hrvatska poruka poslužitelja ide uz njega u zagradi (`apiMessage`).
 */
/**
 * Backup kontrolera (`spaas.db` i `keys/`) na cilj backupa. `unavailableCode`: zašto se ne radi
 * (CONTROLLER_BACKUP_UNAVAILABLE u JVM imageu, _NO_TARGET, _UNSUPPORTED_TARGET) ili null.
 */
export interface ControllerBackupStatus {
	available: boolean;
	unavailableCode: string | null;
	running: boolean;
	lastAttempt: string | null;
	lastSuccess: string | null;
	snapshotId: string | null;
	errorCode: string | null;
	errorDetail: string | null;
	trigger: 'schedule' | 'change' | 'manual' | null;
	recoveryKeys: number;
	nextRun: string | null;
}

export function describe(e: unknown): string {
	if (e instanceof ApiError) {
		const m = apiMessage(e);
		return t('greska.opcenito', { poruka: m.detail ? `${m.text} (${m.detail})` : m.text });
	}
	return t('greska.mreza');
}

interface Options {
	/** false za prijavu: neuspjela prijava ne smije preusmjeravati */
	redirectOn401?: boolean;
	/** tijelo je tekst ovog tipa (npr. YAML profila), ne JSON */
	contentType?: string;
	/** odgovor je tekst (npr. YAML), ne JSON */
	text?: boolean;
	/** dodatna zaglavlja (npr. token postavljanja) */
	headers?: Record<string, string>;
}

async function request<T>(method: string, path: string, body?: unknown, opts: Options = {}): Promise<T> {
	const headers: Record<string, string> = {
		Accept: opts.text ? 'application/yaml, text/plain' : 'application/json',
		...opts.headers
	};
	if (body !== undefined) headers['Content-Type'] = opts.contentType ?? 'application/json';
	const res = await fetch(path, {
		method,
		credentials: 'same-origin',
		headers,
		body: body === undefined ? undefined : opts.contentType ? String(body) : JSON.stringify(body)
	});
	const text = await res.text();
	if (res.ok && opts.text) {
		return text as T;
	}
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
		perm?: string;
		errorId?: string;
	};
	const message = err.error ?? res.statusText;
	if (res.status === 401) {
		if (opts.redirectOn401 !== false && !location.pathname.startsWith('/login')) {
			await goto('/login');
		}
		throw new UnauthorizedError(401, message, null, err.code ?? null);
	}
	if (res.status === 403) {
		throw new ForbiddenError(message, err.code ?? null, err.perm ?? null);
	}
	if (res.status === 429) {
		const after = Number(res.headers.get('Retry-After'));
		throw new ThrottledError(message, Number.isFinite(after) && after > 0 ? after : null, err.code ?? null);
	}
	if (res.status === 409) {
		throw new ConflictError(message, err.currentHead ?? null, err.code ?? null);
	}
	if (res.status === 422) {
		throw new ValidationError(message, err.violations ?? [], err.code ?? null);
	}
	throw new ApiError(res.status, message, err.errorId ?? null, err.code ?? null);
}

const enc = encodeURIComponent;

export const api = {
	/** 204 (`null`): prijavljen; 200: sljedeći korak (TOTP ili upis TOTP-a) */
	login: (username: string, password: string) =>
		request<LoginStep | null>('POST', '/api/auth/login', { username, password }, { redirectOn401: false }),
	/** drugi korak prijave: kod iz aplikacije za kartu iz koraka lozinke */
	loginTotp: (ticket: string, code: string) =>
		request<LoginStep | null>('POST', '/api/auth/totp', { ticket, code }, { redirectOn401: false }),
	/** prvi upis TOTP-a: prvi kod iz aplikacije potvrđuje tajnu i završava prijavu */
	loginEnroll: (ticket: string, code: string) =>
		request<LoginStep | null>('POST', '/api/auth/totp/enroll', { ticket, code }, { redirectOn401: false }),
	logout: () => request<void>('POST', '/api/auth/logout'),
	/** promjena vlastite lozinke lokalnog računa (i breakglassa); ostale sesije korisnika se opozivaju */
	changePassword: (old: string, password: string) =>
		request<void>('POST', '/api/auth/password', { old, new: password }),
	me: () => request<Me>('GET', '/api/auth/me'),
	/** jezik sučelja prijavljenog korisnika; dopušten i u načinu „prikaži kao“; 422 `LANG_UNKNOWN` */
	setLang: (lang: string) => request<void>('PUT', '/api/auth/lang', { lang }),
	/** bez prijave: zadani jezik klastera za stranicu prijave (ništa osjetljivo) */
	publicInfo: () => request<PublicInfo>('GET', '/api/public', undefined, { redirectOn401: false }),
	/** čarobnjak postavljanja: token samo u zaglavlju (nikad u URL-u ni tijelu), 401 ne vodi na prijavu */
	setupInfo: (token: string) =>
		request<SetupInfo>('GET', '/api/setup', undefined, { redirectOn401: false, headers: { [SETUP_HEADER]: token } }),
	setupProbe: (token: string, repo: string, hostKey: string | null) =>
		request<SetupRepoProbe>(
			'POST',
			'/api/setup/repo-probe',
			{ repo, hostKey },
			{ redirectOn401: false, headers: { [SETUP_HEADER]: token } }
		),
	setup: (token: string, body: SetupRequest) =>
		request<SetupDone>('POST', '/api/setup', body, { redirectOn401: false, headers: { [SETUP_HEADER]: token } }),
	/** „prikaži kao“ (provjera prava): sesija dobiva prava drugog korisnika, samo za čitanje; traži `users.manage` */
	viewAs: (username: string) => request<void>('POST', '/api/auth/view-as', { username }),
	/** kraj načina „prikaži kao“ */
	endViewAs: () => request<void>('DELETE', '/api/auth/view-as'),
	/** pažnja „breakglass je korišten“ je pregledana (ne smije je označiti sam breakglass) */
	breakglassReviewed: () => request<void>('DELETE', '/api/auth/breakglass-used'),
	users: () => request<UserView[]>('GET', '/api/users'),
	roles: () => request<RbacView>('GET', '/api/rbac'),
	/** novi lokalni korisnik (201); lozinka najmanje 12 znakova */
	createUser: (req: { username: string; displayName: string; password: string }) =>
		request<UserView>('POST', '/api/users', req),
	/** polja koja nisu poslana se ne mijenjaju; lozinka i `disabled: true` opozivaju sesije korisnika */
	updateUser: (username: string, req: { displayName?: string; password?: string; disabled?: boolean }) =>
		request<UserView>('PUT', `/api/users/${enc(username)}`, req),
	/** briše račun (ili poznatog LDAP korisnika), njegove sesije i izravne dodjele */
	deleteUser: (username: string) => request<void>('DELETE', `/api/users/${enc(username)}`),
	resetTotp: (username: string) => request<void>('POST', `/api/users/${enc(username)}/totp/reset`),
	/** moj javni SSH ključ za nodeove (ide na nodeove samo uz `node.manage` na cijelom klasteru) */
	mySshKey: () => request<SshKeyView>('GET', '/api/auth/ssh-key'),
	/** 422 `SSH_KEY_INVALID`; nije dopušteno u načinu „prikaži kao“ */
	setMySshKey: (key: string) => request<SshKeyChange>('PUT', '/api/auth/ssh-key', { key }),
	deleteMySshKey: () => request<SshKeyChange>('DELETE', '/api/auth/ssh-key'),
	userSshKey: (username: string) => request<SshKeyView>('GET', `/api/users/${enc(username)}/ssh-key`),
	setUserSshKey: (username: string, key: string) =>
		request<SshKeyChange>('PUT', `/api/users/${enc(username)}/ssh-key`, { key }),
	deleteUserSshKey: (username: string) => request<SshKeyChange>('DELETE', `/api/users/${enc(username)}/ssh-key`),
	/** zamjenjuje izravne dodjele korisnika jednim commitom `rbac.yml` */
	setAssignments: (username: string, list: { role: string; scope: string }[]) =>
		request<CommitResult>('PUT', `/api/users/${enc(username)}/assignments`, list),
	/** sve uloge osim `admin`; 409 kad se repo pomaknuo od `expectedHead` */
	saveRoles: (roles: { id: string; name: string; perms: string[] }[], expectedHead: string) =>
		request<CommitResult>('PUT', '/api/rbac/roles', { roles, expectedHead }),
	/** tekst `rbac.yml` za popravak (dok je neispravan, smije samo breakglass) */
	rbacRaw: () => request<RbacRaw>('GET', '/api/rbac/raw'),
	saveRbacRaw: (yaml: string, expectedHead: string) =>
		request<CommitResult>('PUT', '/api/rbac/raw', { yaml, expectedHead }),
	ldap: () => request<LdapView>('GET', '/api/ldap'),
	/** `bindPassword` null: lozinka se ne mijenja (promjena adrese je traži, 422 BIND_PASSWORD_REQUIRED) */
	saveLdap: (settings: LdapSettings, bindPassword: string | null, expectedHead: string) =>
		request<{ commit: string; warnings: string[] }>('PUT', '/api/ldap', { settings, bindPassword, expectedHead }),
	/** test veze s upisanim postavkama (bez lozinke: spremljena, samo za istu adresu); retci ishoda */
	testLdap: (settings: LdapSettings, bindPassword: string | null) =>
		request<{ lines: string[] }>('POST', '/api/ldap/test', { settings, bindPassword }),
	/** korisnik i dodjele iz spremljenih postavki (404 nije pronađen, 503 LDAP ne radi) */
	testLdapUser: (username: string) => request<LdapTestUser>('POST', '/api/ldap/test-user', { username }),
	/**
	 * sinkronizacija kao posao; `force` onemogućuje i iznad praga (potvrda administratora), a uz `confirmEmpty` i kad
	 * LDAP ne vrati nijednog poznatog korisnika
	 */
	syncLdap: (force: boolean, confirmEmpty = false) =>
		request<JobRef>('POST', '/api/ldap/sync', { force, confirmEmpty }),
	audit: (query: AuditQuery) => {
		const p = new URLSearchParams();
		if (query.user) p.set('user', query.user);
		if (query.action) p.set('action', query.action);
		if (query.q) p.set('q', query.q);
		if (query.before != null) p.set('before', String(query.before));
		if (query.limit) p.set('limit', String(query.limit));
		return request<AuditPage>('GET', `/api/audit?${p.toString().replace(/\+/g, '%20')}`);
	},
	auditActions: () => request<string[]>('GET', '/api/audit/actions'),
	/** `full`: cijeli lanac (inače od zadnjeg provjerenog reda) */
	auditVerify: (full = false) =>
		request<{ ok: boolean; brokenAt: number | null }>('GET', `/api/audit/verify${full ? '?full=true' : ''}`),
	status: () => request<Status>('GET', '/api/status'),
	services: () => request<ServiceSummary[]>('GET', '/api/services'),
	service: (name: string) => request<ServiceDetail>('GET', `/api/services/${enc(name)}`),
	save: (name: string, req: SaveRequest) => request<SaveResponse>('PUT', `/api/services/${enc(name)}`, req),
	/** stupac „Promijenjeno“ kartice .env: ključ → zadnja promjena (samo vrijeme i autor) */
	envHistory: (name: string) =>
		request<Record<string, EnvKeyChange>>('GET', `/api/services/${enc(name)}/env-history`),
	/** kartica Pristup: svi koji imaju pristup servisu (izravno, oznaka, LDAP grupa, app.yml) */
	serviceAccess: (name: string) => request<AccessRow[]>('GET', `/api/services/${enc(name)}/access`),
	serviceTls: (name: string) => request<{ certs: TlsCert[] }>('GET', `/api/services/${enc(name)}/tls`),
	deliverTls: (name: string) => request<{ jobId: string }>('POST', `/api/services/${enc(name)}/tls/deliver`),
	accessOptions: (name: string) => request<AccessOptions>('GET', `/api/services/${enc(name)}/access/options`),
	/** izravna dodjela uloge na servis (commit rbac.yml) */
	grantAccess: (name: string, user: string, role: string) =>
		request<{ commit: string }>('POST', `/api/services/${enc(name)}/access`, { user, role }),
	/** uklanja samo izravnu dodjelu s opsegom tog servisa */
	revokeAccess: (name: string, user: string, role: string) =>
		request<{ commit: string }>('DELETE', `/api/services/${enc(name)}/access`, { user, role }),
	/**
	 * „Prikaži“ tajnu .env-a (traži `svc.secrets`; svaki prikaz je u auditu, odgovor se ne sprema u predmemoriju).
	 * Vrijednost se drži samo u memoriji kartice i skriva nakon 30 s.
	 */
	revealEnv: (name: string, key: string) =>
		request<{ value: string }>('POST', `/api/services/${enc(name)}/env/reveal`, { key }),
	saveSettings: (name: string, req: SettingsRequest) =>
		request<SaveResponse>('PUT', `/api/services/${enc(name)}/settings`, req),
	/** brisanje usklađenog servisa kao posao (završni backup prije svega); `confirmName` mora biti točno ime */
	deleteService: (name: string, confirmName: string) =>
		request<{ jobId: string }>('DELETE', `/api/services/${enc(name)}`, { confirmName }),
	/** pregled premještanja: veličina podataka, procjena zastoja, ostali nodeovi sa slobodnim RAM-om */
	moveOptions: (name: string) => request<MoveOptions>('GET', `/api/services/${enc(name)}/move`),
	/** administrator potvrđuje da je premještanje koje čeka razrješenje riješeno ručno (upisano ime) */
	resolveMove: (name: string, confirmName: string) =>
		request<void>('POST', `/api/services/${enc(name)}/move/resolve`, { confirmName }),
	/** pažnja prekinutog ili neuspjelog premještanja je pregledana */
	dismissMoveAttention: (name: string) => request<void>('DELETE', `/api/services/${enc(name)}/move/attention`),
	/** premještanje na drugi node kao posao; `confirmName` mora biti točno ime */
	moveService: (name: string, node: string, confirmName: string) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(name)}/move`, { node, confirmName }),
	/** obrisani servisi: čuvanje završne snimke i spremnost za trajno brisanje */
	deletedServices: () => request<DeletedService[]>('GET', '/api/backups/deleted'),
	/** trajno brisanje backupa obrisanog servisa; `confirmData` (ime) samo uz `includeData` */
	purgeDeleted: (name: string, req: { confirmName: string; includeData: boolean; confirmData?: string }) =>
		request<{ jobId: string }>('POST', `/api/backups/deleted/${enc(name)}/purge`, req),
	/** preuzet, neusklađen servis izlazi iz gita; izvorni projekt na nodeu radi dalje */
	releaseService: (name: string) => request<{ commit: string }>('POST', `/api/services/${enc(name)}/release`),
	dnsCheck: (domain: string) => request<DnsCheck>('GET', `/api/dns/check?domain=${enc(domain)}`),
	history: (limit = 50, service?: string) =>
		request<Timeline>(
			'GET',
			`/api/history?limit=${limit}${service ? `&service=${enc(service)}` : ''}`
		),
	/** commiti koji mijenjaju Caddyfile ili caddy/conf/* */
	caddyHistory: (limit = 20) => request<Timeline>('GET', `/api/history?limit=${limit}&area=caddy`),
	diff: (id: string) => request<{ diff: string }>('GET', `/api/history/${enc(id)}`),
	rollbackPlan: (id: string) => request<RollbackPlan>('GET', `/api/history/${enc(id)}/rollback`),
	rollback: (id: string, confirmName: string) =>
		request<{ jobId: string }>('POST', `/api/history/${enc(id)}/rollback`, { confirmName }),
	externalCaddy: () => request<ExternalCaddyView>('GET', '/api/caddy/external'),
	/** čita gateway i nakratko zapisuje probnu stranicu u spaasovu datoteku; ništa se ne učitava */
	checkExternalCaddy: (container: string) =>
		request<ExternalCaddyCheck>('POST', '/api/caddy/external/check', { container }),
	enableExternalCaddy: (container: string) =>
		request<{ jobId: string }>('POST', '/api/caddy/external/enable', { container }),
	disableExternalCaddy: () => request<{ jobId: string }>('POST', '/api/caddy/external/disable'),
	caddyManual: () => request<CaddyManual>('GET', '/api/caddy/manual'),
	saveCaddyManual: (text: string, expectedHead: string) =>
		request<RouteSaved>('PUT', '/api/caddy/manual', { text, expectedHead }),
	saveCaddyBlock: (index: number, text: string, expectedBlock: string, expectedHead: string) =>
		request<RouteSaved>('PUT', `/api/caddy/manual/blocks/${index}`, { text, expectedHead, expectedBlock }),
	convertCaddyBlock: (index: number, req: CaddyConvertRequest) =>
		request<RouteSaved>('POST', `/api/caddy/manual/blocks/${index}/convert`, req),
	caddyConf: (path: string) => request<{ path: string; text: string }>('GET', `/api/caddy/conf?path=${enc(path)}`),
	saveCaddyConf: (path: string, text: string, expectedHead: string) =>
		request<RouteSaved>('PUT', '/api/caddy/conf', { path, text, expectedHead }),
	drift: () => request<Drift[]>('GET', '/api/drift'),
	/**
	 * `files`: odabrane datoteke (prazno: sve; za servis ostale ostaju iz gita). `revertUnapplied`: izričito poništava
	 * commit koji je samo commitan (inače 422 COMMIT_NOT_APPLIED). Drift s `acceptBlocked` daje 422 DRIFT_NOT_ACCEPTABLE.
	 */
	acceptDrift: (
		kind: DriftKind,
		subject: string,
		opts: { files?: string[]; revertUnapplied?: boolean; acceptMissingEnv?: boolean } = {}
	) =>
		request<DriftAccepted>('POST', `/api/drift/${enc(kind)}/${enc(subject)}/accept`, {
			files: opts.files ?? [],
			revertUnapplied: opts.revertUnapplied ?? false,
			// .env koji na nodeu nedostaje briše vrijednosti iz gita: samo uz izričitu potvrdu (inače 422)
			...(opts.acceptMissingEnv ? { acceptMissingEnv: true } : {})
		}),
	/**
	 * `applyError`: servis je primijenjen, a Caddyfile ili vatrozid edgea (samo commitan servis) čekaju ponovni pokušaj.
	 * Drift noda: `jobId` posla pregazivanja (ako je pokrenut) i `note` (preuzeti server: profil kroz ojačavanje).
	 */
	overwriteDrift: (kind: DriftKind, subject: string) =>
		request<{ applyError?: string; jobId?: string; note?: string }>(
			'POST',
			`/api/drift/${enc(kind)}/${enc(subject)}/overwrite`
		),
	/** {@code node}/{@code domain}: pregled za izabrani node (na ne-edge nodeu objava na wg IP-u, bez mreže edge). */
	importCompose: (name: string, compose: string, node?: string, domain?: string | null) =>
		request<ImportResponse>('POST', '/api/import', { name, compose, node, domain }),
	nodes: () => request<NodeSummary[]>('GET', '/api/nodes'),
	/** predlošci za čarobnjak (ugrađeni i iz repoa, uključujući vendorane iz kataloga) */
	templates: () => request<TemplateInfo[]>('GET', '/api/templates'),
	template: (id: string) => request<TemplateDetail>('GET', `/api/templates/${enc(id)}`),
	/** korak Pregled čarobnjaka; ništa se ne commita */
	servicePreview: (req: WizardRequest) => request<WizardPreview>('POST', '/api/services/preview', req),
	/** stvaranje servisa iz čarobnjaka (commit, primjena, HTTPS, postInstall, prvi backup) */
	createService: (req: WizardRequest) => request<WizardCreated>('POST', '/api/services', req),
	/** lozinke novog servisa još jednom (isti korisnik, 15 min), ako se odgovor na stvaranje izgubio; inače 404 */
	initialCredentials: (service: string) =>
		request<{ credentials: EnvEntry[] }>('GET', `/api/services/${enc(service)}/initial-credentials`),
	/** bez hostKey samo otisak; s potvrđenim otiskom i prijava ključem kontrolera (distribucija, hardver) */
	probeNode: (address: string, port: number, hostKey?: string, basePath?: string) =>
		request<NodeProbe>('POST', '/api/nodes/probe', hostKey ? { address, port, hostKey, basePath } : { address, port }),
	/** existing: {commit, jobId} (instalacija spaas-node); provision: {jobId} posla pripreme */
	addNode: (req: AddNodeRequest) =>
		request<{ commit?: string; jobId: string; warnings?: CodedWarning[] }>('POST', '/api/nodes', req),
	previewScript: (req: PreviewRequest) => request<{ script: string }>('POST', '/api/nodes/preview', req),
	resumeProvision: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/provision`),
	/** ponovna instalacija spaas-node (kolektor metrika, backup) kao posao; 409 NODE_BUSY dok node radi drugo */
	installNode: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/install`),
	/** ponovna instalacija spaas-node na svim nodeovima, jedan po jedan, kao jedan posao (zauzeti se preskaču) */
	installAllNodes: () => request<JobRef>('POST', '/api/nodes/install-all'),
	/** cordon: false isključuje node iz preporuke smještaja novih servisa */
	setSchedulable: (node: string, value: boolean) =>
		request<{ commit: string }>('PUT', `/api/nodes/${enc(node)}/schedulable`, { value }),
	/** način rada noda; 409 kad se repo pomaknuo ili je node zauzet, 422 AGENT_NOT_ON_EDGE / NO_WG_IP */
	setNodeMode: (node: string, mode: NodeMode, expectedHead: string | null) =>
		request<NodeModeResult>('PUT', `/api/nodes/${enc(node)}/mode`, { mode, expectedHead }),
	attention: () => request<Record<string, Issue[]>>('GET', '/api/attention/nodes'),
	nodeAttention: (node: string) => request<Issue[]>('GET', `/api/attention/nodes/${enc(node)}`),
	handshakes: () => request<Handshakes>('GET', '/api/attention/handshakes'),
	/** jedan popis „treba pažnju“, filtriran po pravima (u „prikaži kao“ prava gledanog korisnika) */
	attentionAll: () => request<AttentionItem[]>('GET', '/api/attention'),
	// metrike (Pregled, Promet i nodeovi traže `node.view`; servis `svc.view`, nevidljiv daje 404)
	metricsOverview: () => request<OverviewMetrics>('GET', '/api/metrics/overview'),
	metricsNodes: () => request<NodeMetricsAll>('GET', '/api/metrics/nodes'),
	metricsNode: (node: string, range: Range) =>
		request<NodeMetricsView>('GET', `/api/metrics/nodes/${enc(node)}?range=${range}`),
	metricsService: (service: string, range: Range) =>
		request<ServiceMetricsView>('GET', `/api/metrics/services/${enc(service)}?range=${range}`),
	metricsTraffic: (range: Range) => request<TrafficView>('GET', `/api/metrics/traffic?range=${range}`),
	// Postavke → Nadzor (`cluster.settings`; u „prikaži kao“ izmjene daju 403 VIEW_AS_READ_ONLY)
	monitoring: () => request<MonitoringView>('GET', '/api/monitoring'),
	/** jedan commit (monitoring.yml i notify.age); 422 NOTIFY_TARGET_NOT_ALLOWED, 409 kad se repo pomaknuo */
	saveMonitoring: (req: MonitoringSave) => request<{ commit: string }>('PUT', '/api/monitoring', req),
	/** probna poruka; 429 najviše jednom u 10 s po kanalu, 422 kanal nije postavljen */
	testNotify: (channel: 'email' | 'webhook') =>
		request<{ ok: boolean; error: string | null }>('POST', '/api/monitoring/test', { channel }),
	monitoringLog: () => request<NotifyLogRow[]>('GET', '/api/monitoring/log'),
	// profili
	profiles: () => request<ProfileInfo[]>('GET', '/api/profiles'),
	profileYaml: (name: string) => request<string>('GET', `/api/profiles/${enc(name)}`, undefined, { text: true }),
	putProfile: (name: string, yaml: string) =>
		request<{ commit: string }>('PUT', `/api/profiles/${enc(name)}`, yaml, { contentType: 'application/yaml' }),
	deleteProfile: (name: string) => request<{ commit: string }>('DELETE', `/api/profiles/${enc(name)}`),
	checkAllProfiles: () => request<JobRef>('POST', '/api/profiles/check-all'),
	nodeProfile: (node: string) => request<ProfileStatus>('GET', `/api/nodes/${enc(node)}/profile`),
	profileCheck: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/profile/check`),
	profileApply: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/profile/apply`),
	setNodeProfiles: (node: string, req: NodeProfilesRequest) =>
		request<{ commit: string }>('PUT', `/api/nodes/${enc(node)}/profiles`, req),
	// sigurnost
	security: (node: string) => request<{ node: string; checks: SecurityCheck[] }>('GET', `/api/nodes/${enc(node)}/security`),
	fail2ban: (node: string) => request<{ jails: Jail[] }>('GET', `/api/nodes/${enc(node)}/fail2ban`),
	unban: (node: string, jail: string, ip: string) =>
		request<void>('POST', `/api/nodes/${enc(node)}/fail2ban/unban`, { jail, ip }),
	fail2banConfig: (node: string) => request<Fail2banConfig>('GET', `/api/nodes/${enc(node)}/fail2ban/config`),
	// vanjske rute i WireGuard peerovi izvan klastera
	routes: () => request<RoutesOverview>('GET', '/api/routes'),
	saveRoute: (name: string, req: RouteRequest) => request<RouteSaved>('PUT', `/api/routes/${enc(name)}`, req),
	deleteRoute: (name: string, expectedHead: string | null) =>
		request<RouteSaved>('DELETE', `/api/routes/${enc(name)}`, { expectedHead }),
	probeRoute: (name: string) => request<ProbeResult>('POST', `/api/routes/${enc(name)}/probe`),
	/** posao: image spaas/caddy s L4 modulom na edgeu, rekreacija Caddyja */
	upgradeCaddy: () => request<{ jobId: string }>('POST', '/api/routes/caddy-image'),
	savePeer: (name: string, req: PeerRequest) => request<PeerSaved>('PUT', `/api/wg/external/${enc(name)}`, req),
	deletePeer: (name: string, expectedHead: string | null) =>
		request<RouteSaved>('DELETE', `/api/wg/external/${enc(name)}`, { expectedHead }),
	webhook: () => request<WebhookStatus>('GET', '/api/webhook'),
	/** nova tajna (i zamjena): tekst tajne je samo u ovom odgovoru */
	rotateWebhookSecret: () => request<{ secret: string; commit: string }>('POST', '/api/webhook/secret'),
	/** briše tajnu; bez tijela (204) kad tajne nije ni bilo */
	disableWebhook: () => request<{ commit: string } | null>('DELETE', '/api/webhook/secret'),
	clusterKeys: () => request<ClusterKey[]>('GET', '/api/cluster/ssh-keys'),
	clusterKey: (name: string) => request<ClusterKey>('GET', `/api/cluster/ssh-keys/${enc(name)}`),
	putClusterKey: (name: string, key: string) => request<KeyChange>('PUT', `/api/cluster/ssh-keys/${enc(name)}`, { key }),
	deleteClusterKey: (name: string) => request<KeyChange>('DELETE', `/api/cluster/ssh-keys/${enc(name)}`),
	// ažuriranja OS-a
	osUpdates: (node: string) => request<OsUpdatesView>('GET', `/api/nodes/${enc(node)}/os-updates`),
	osUpdatesCheck: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/os-updates/check`),
	updateNode: (node: string, req: UpdateRequest) => request<JobRef>('POST', `/api/nodes/${enc(node)}/update`, req),
	rebootNode: (node: string) => request<JobRef>('POST', `/api/nodes/${enc(node)}/reboot`),
	rollingUpdate: (req: RollingRequest) => request<JobRef>('POST', '/api/nodes/update', req),
	// postupno ojačavanje preuzetog servera
	hardening: (node: string) => request<HardeningView>('GET', `/api/adopt/${enc(node)}/hardening`),
	hardeningRun: (node: string, id: string, req: HardeningRequest) =>
		request<JobRef>('POST', `/api/adopt/${enc(node)}/hardening/${enc(id)}`, req),
	hardeningRevert: (node: string, id: string) =>
		request<JobRef>('POST', `/api/adopt/${enc(node)}/hardening/${enc(id)}/revert`, { confirm: true }),
	hardeningSkip: (node: string, id: string) =>
		request<HardeningView>('POST', `/api/adopt/${enc(node)}/hardening/${enc(id)}/skip`, { confirm: true }),
	discovery: (node: string) => request<DiscoveryReport>('GET', `/api/nodes/${enc(node)}/discovery`),
	adoptImport: (node: string, project: string, service: string) =>
		request<AdoptImportResult>('POST', '/api/adopt/import', { node, project, service }),
	caddyPlan: (node: string) => request<CaddyPlan>('POST', '/api/adopt/caddy/plan', { node }),
	caddyTakeover: (node: string) => request<{ jobId: string }>('POST', '/api/adopt/caddy/takeover', { node }),
	convertPlan: (req: ConvertRequest) => request<ConversionPlan>('POST', '/api/adopt/convert/plan', req),
	convert: (req: ConvertRequest) => request<{ jobId: string }>('POST', '/api/adopt/convert', req),
	/** ponovni postInstall servisa čija ruta čeka njegov uspjeh (pažnja post-install-pending) */
	rerunPostInstall: (service: string) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/post-install`),
	convertAbort: (service: string) =>
		request<{ jobId: string }>('POST', '/api/adopt/convert/abort', { service }),
	job: (id: string) => request<JobSnapshot>('GET', `/api/jobs/${enc(id)}`),
	containerStates: (service: string) =>
		request<ContainerState[]>('GET', `/api/services/${enc(service)}/containers`),
	action: (service: string, action: 'restart' | 'stop' | 'start') =>
		request<ActionResult>('POST', `/api/services/${enc(service)}/actions/${action}`),
	logs: (service: string, tail: number) =>
		request<{ text: string }>('GET', `/api/services/${enc(service)}/logs?tail=${tail}`),
	/** Postavke → Klaster */
	clusterSettings: () => request<ClusterSettingsView>('GET', '/api/cluster/settings'),
	/** jedan commit: cluster.yml i (kad se mijenja domena ili e-mail) Caddyfile */
	putClusterSettings: (body: ClusterSettingsRequest) =>
		request<ClusterSettingsSaved>('PUT', '/api/cluster/settings', body),
	/** vrijednosti idu samo u .env Caddyja na edgeu; posao rekreira Caddy */
	putClusterDns: (body: DnsSettingsRequest) =>
		request<{ commit: string; jobId: string }>('PUT', '/api/cluster/settings/dns', body),
	probeGitRemote: (url: string) => request<RemoteProbe>('POST', '/api/cluster/git-remote/probe', { url }),
	/** 202: kontroler se ponovno pokreće s novim remoteom */
	changeGitRemote: (body: RemoteChangeRequest) =>
		request<{ restart: boolean }>('POST', '/api/cluster/git-remote', body),
	/** Postavke → Klaster → Verzija spaasa */
	selfUpgrade: () => request<SelfUpgradeOverview>('GET', '/api/system/upgrade'),
	selfUpgradePlan: (tag: string) =>
		request<SelfUpgradePlan>('GET', `/api/system/upgrade/plan?tag=${encodeURIComponent(tag)}`),
	startSelfUpgrade: (body: { tag: string; expectedHead: string }) =>
		request<{ jobId: string }>('POST', '/api/system/upgrade', body),
	/** 202: tagovi se dohvaćaju u pozadini; prečesto 429 */
	refreshSelfUpgrade: () => request<{ refreshing: boolean }>('POST', '/api/system/upgrade/refresh'),
	/** Postavke → Klaster → Mreža */
	networkStatus: () => request<NetworkStatus>('GET', '/api/cluster/network'),
	/** SSH provjera nodeova; ništa se ne mijenja */
	networkPreflight: (to: string) =>
		request<NetworkPreflight>('GET', `/api/cluster/network/preflight?to=${encodeURIComponent(to)}`),
	startNetworkSwitch: (body: { to: string; expectedHead: string; acceptRisks: string[] }) =>
		request<{ jobId: string }>('POST', '/api/cluster/network', body),
	/** nastavak: provjera se ponavlja, a njezina upozorenja treba ponovno prihvatiti */
	resumeNetworkSwitch: (expectedHead: string, acceptRisks: string[]) =>
		request<{ jobId: string }>('POST', '/api/cluster/network/resume', { expectedHead, acceptRisks }),
	/** null dok cilj nije postavljen (204) */
	backupTarget: () => request<BackupTarget | null>('GET', '/api/backup/target'),
	/** commit i posao ponovne instalacije skripti svih servisa */
	putBackupTarget: (target: BackupTarget) => request<{ commit: string; jobId: string }>('PUT', '/api/backup/target', target),
	/** cilj „isključeno“: miče backup iz cluster.yml; null (204) kad cilja nije ni bilo */
	removeBackupTarget: () => request<{ commit: string; jobId: string } | null>('DELETE', '/api/backup/target'),
	/** host ključ SFTP cilja bez prijave; korisnik potvrđuje otisak, hostKey ide u sftpHostKey */
	probeBackupTarget: (url: string) =>
		request<{ fingerprint: string; hostKey: string }>('POST', '/api/backup/target/probe', { url }),
	/** imena ključeva vjerodajnica svih nodeova jednim zahtjevom */
	allNodeCredentials: () => request<Record<string, string[]>>('GET', '/api/backup/node-credentials'),
	/** vjerodajnice: GET vraća samo imena ključeva, PUT zamjenjuje sve */
	adminCredentials: () => request<{ keys: string[] }>('GET', '/api/backup/admin-credentials'),
	/** vjerodajnice klastera samo za čitanje: dohvat snimke na drugom nodeu (kopija, premještanje) */
	readerCredentials: () => request<{ keys: string[] }>('GET', '/api/backup/reader-credentials'),
	putReaderCredentials: (env: Record<string, string>) =>
		request<{ commit: string; keys: string[] }>('PUT', '/api/backup/reader-credentials', { env }),
	putAdminCredentials: (env: Record<string, string>) =>
		request<{ commit: string; keys: string[] }>('PUT', '/api/backup/admin-credentials', { env }),
	nodeCredentials: (node: string) => request<{ keys: string[] }>('GET', `/api/nodes/${enc(node)}/backup-credentials`),
	putNodeCredentials: (node: string, env: Record<string, string>) =>
		request<{ commit: string; keys: string[]; jobId: string }>('PUT', `/api/nodes/${enc(node)}/backup-credentials`, {
			env
		}),
	backups: () => request<BackupSummary[]>('GET', '/api/backups'),
	/** uspješni i neuspješni backupi u zadnja 24 h */
	backupsLast24h: () => request<{ ok: number; failed: number }>('GET', '/api/backups/last24h'),
	snapshots: (service: string) => request<Snapshot[]>('GET', `/api/services/${enc(service)}/backups`),
	backupPlan: (service: string) => request<BackupPlan>('GET', `/api/services/${enc(service)}/backup-plan`),
	runBackup: (service: string) => request<{ jobId: string }>('POST', `/api/services/${enc(service)}/backups/run`),
	verifyBackup: (service: string) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/backups/verify`),
	restorePlan: (service: string, req: RestoreRequest) =>
		request<RestorePlanView>('POST', `/api/services/${enc(service)}/restore/plan`, req),
	restore: (service: string, req: RestoreRequest) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/restore`, req),
	controllerBackup: () => request<ControllerBackupStatus>('GET', '/api/system/controller-backup'),
	runControllerBackup: () => request<{ jobId: string }>('POST', '/api/system/controller-backup/run'),
	maintenance: (kind: 'check' | 'prune') => request<{ jobId: string }>('POST', `/api/backup/maintenance/${kind}`),
	// katalozi predložaka
	catalogs: () => request<CatalogSourceView[]>('GET', '/api/templates/catalogs'),
	/** dodaje ili mijenja izvor: commit cluster.yml */
	putCatalogSource: (name: string, url: string, ref: string) =>
		request<{ commit: string }>('PUT', `/api/templates/catalogs/${enc(name)}`, { url, ref }),
	removeCatalogSource: (name: string) => request<{ commit: string }>('DELETE', `/api/templates/catalogs/${enc(name)}`),
	/** dohvat s interneta kao posao; greška je uz izvor u popisu; 409 CATALOG_BUSY dok dohvat traje */
	refreshCatalogs: () => request<JobRef>('POST', '/api/templates/catalogs/refresh'),
	refreshCatalog: (name: string) => request<JobRef>('POST', `/api/templates/catalogs/${enc(name)}/refresh`),
	/** izričito prihvaća novi commit pomaknutog taga (commit cluster.yml) */
	pinCatalog: (name: string, commit: string) =>
		request<{ commit: string }>('POST', `/api/templates/catalogs/${enc(name)}/pin`, { commit }),
	catalogDiff: (name: string, id: string) =>
		request<CatalogDiff>('GET', `/api/templates/catalogs/${enc(name)}/entries/${enc(id)}/diff`),
	/** vendoranje u templates/<id>/ (i nadogradnja); HEAD i commit kataloga iz diffa su potvrda */
	vendorCatalogTemplate: (name: string, id: string, req: VendorRequest) =>
		request<{ commit: string }>('POST', `/api/templates/catalogs/${enc(name)}/entries/${enc(id)}/vendor`, req),
	// nadogradnje: tagovi samo iz predmemorije; osvježavanje ide u pozadini (429 REFRESH_TOO_SOON prečesto)
	upgrades: (service: string) => request<UpgradeOptions>('GET', `/api/services/${enc(service)}/upgrades`),
	refreshUpgrades: (service: string) =>
		request<{ refreshing: boolean }>('POST', `/api/services/${enc(service)}/upgrades/refresh`),
	/** koraci, diff composea i upozorenja; 422 za nedopušten zahtjev */
	upgradePlan: (service: string, req: UpgradeRequest) =>
		request<UpgradePlan>('POST', `/api/services/${enc(service)}/upgrade/plan`, req),
	/** posao nadogradnje; 422 (TAG_NOT_OFFERED, SERVICE_NOT_IN_SYNC, BACKUP_RUNNING…), 409 HEAD, NODE_BUSY, SERVICE_BUSY */
	startUpgrade: (service: string, req: UpgradeRequest) =>
		request<{ jobId: string }>('POST', `/api/services/${enc(service)}/upgrade`, req),
	/** pažnja prekinute ili neuspjele nadogradnje je pregledana i nestaje */
	dismissUpgradeAttention: (service: string) =>
		request<void>('DELETE', `/api/services/${enc(service)}/upgrade/attention`),
	/**
	 * potvrda da je nedovršena nova glavna verzija Postgresa riješena (ime servisa); kontroler provjerava na nodeu,
	 * 409 PG_MAJOR_UNRESOLVED kad upisani direktorij nije na mjestu
	 */
	/** Pažnja starih direktorija kojih na nodeu više nema nestaje; `present`: putanje koje još postoje. */
	dismissKeptDirs: (service: string) =>
		request<{ removed: number; present: string[] }>('DELETE', `/api/services/${enc(service)}/upgrade/kept-dirs`),
	releasePgMajor: (service: string, confirm: string) =>
		request<void>(
			'DELETE',
			`/api/services/${enc(service)}/upgrade/pg-major?confirm=${encodeURIComponent(confirm)}`
		),
	registries: () => request<RegistryView[]>('GET', '/api/registries'),
	/** commit cluster.yml i šifriranih vjerodajnica */
	putRegistry: (host: string, req: RegistryRequest) =>
		request<{ commit: string }>('PUT', `/api/registries/${enc(host)}`, req),
	deleteRegistry: (host: string) => request<{ commit: string }>('DELETE', `/api/registries/${enc(host)}`),
	/** uklanja samo vjerodajnice; zapis registryja ostaje */
	deleteRegistryCredentials: (host: string) =>
		request<{ commit: string }>('DELETE', `/api/registries/${enc(host)}/credentials`),
	/** Postavke → Tajne: popis .age datoteka i primatelja, bez vrijednosti */
	secrets: () => request<SecretsOverview>('GET', '/api/secrets'),
	/** Dodaje recovery ključ (samo javni age1…): sve .age datoteke se ponovno šifriraju u jednom commitu. */
	addRecoveryKey: (label: string, recipient: string) =>
		request<Reencrypted>('POST', '/api/secrets/recipients', { label, recipient }),
	removeRecoveryKey: (recipient: string) =>
		request<Reencrypted>('DELETE', `/api/secrets/recipients/${enc(recipient)}`),
	/** Rotacija ključa klastera kao posao; potvrda je ime klastera. */
	rotateClusterKey: (confirm: string) => request<{ jobId: string }>('POST', '/api/secrets/rotate', { confirm })
};
