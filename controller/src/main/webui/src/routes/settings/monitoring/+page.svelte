<script lang="ts">
	import { viewingAs } from '#lib/access.ts';
	import {
		api,
		ConflictError,
		describe,
		ThrottledError,
		ValidationError,
		type MonitoringConfig,
		type MonitoringView,
		type NotifyLogRow,
		type NodeOverride,
		type Thresholds
	} from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import { targetField } from '#lib/monitoring.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Panel from '#lib/ui/Panel.svelte';
	import Slider from '#lib/ui/Slider.svelte';

	/**
	 * Postavke → Nadzor: pragovi (globalni i po nodeu) i obavijesti (e-pošta, webhook) iz `cluster/monitoring.yml`.
	 * Tajne (SMTP lozinka, URL i tajna webhooka) se samo upisuju: kontroler ih nikad ne vraća, polja se ne
	 * popunjavaju; prikazuje se samo jesu li postavljene i host webhooka. Spremanje je jedan commit (kao LDAP).
	 */
	const KINDS = [
		'node-cpu',
		'node-mem',
		'node-disk',
		'node-unreachable',
		'cert-expiring',
		'backup-failed',
		'backup-late',
		'drift',
		'apply-failed',
		'notify-failed',
		'metrics-unavailable',
		'clock-skew'
	];

	type ThKey = keyof Thresholds;
	const TH_KEYS: ThKey[] = ['cpu', 'mem', 'disk', 'diskCritical', 'cpuWindowMinutes'];
	const TH_LABEL: Record<ThKey, string> = {
		cpu: 'nadzor.cpu',
		mem: 'nadzor.ram',
		disk: 'nadzor.disk',
		diskCritical: 'nadzor.diskKriticno',
		cpuWindowMinutes: 'nadzor.prozor'
	};

	interface Form {
		thresholds: Thresholds;
		/** nadjačanja: prazno polje (null ili '') prati globalni prag */
		nodes: { node: string; o: Record<ThKey, number | string | null> }[];
		minSeverity: string;
		kinds: string[];
		repeatHours: number;
		resolved: boolean;
		emailOn: boolean;
		host: string;
		port: number;
		security: string;
		user: string;
		from: string;
		to: string;
		webhookFormat: string;
		allowHosts: string;
	}

	let view = $state<MonitoringView | null>(null);
	let form = $state<Form | null>(null);
	let log = $state<NotifyLogRow[]>([]);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	let fieldErr = $state<{ email?: string; webhook?: string; password?: string }>({});
	/** tajne: prazno polje = bez promjene; kvačica „obriši“ šalje prazan tekst */
	let smtpPassword = $state('');
	let webhookUrl = $state('');
	let webhookSecret = $state('');
	let delPassword = $state(false);
	let delUrl = $state(false);
	let delSecret = $state(false);
	let addNode = $state('');
	let confirmSave = $state<string | null>(null);
	let testResult = $state<Record<string, { ok: boolean; text: string }>>({});
	/** 409: repo se pomaknuo; obrazac ostaje, „učitaj ponovno“ osvježava samo HEAD i stanje tajni */
	let conflict = $state(false);
	/** tajne se mogu brisati kad su postavljene ili kad se notify.age ne može pročitati (oporavak) */
	function canDelete(set: boolean): boolean {
		return set || !!view?.secrets.error;
	}

	const ro = $derived(viewingAs(session.me));
	/** kritični prag diska ispod praga diska (globalno ili spojeno za node): kontroler bi odbio, spremanje je ugašeno */
	const diskInvalid = $derived(
		!!form &&
			(form.thresholds.diskCritical < form.thresholds.disk ||
				form.nodes.some((x) => {
					const m = withFallback(x.o, form!.thresholds);
					return m.diskCritical < m.disk;
				}))
	);
	const allKinds = $derived([...new Set([...KINDS, ...(form?.kinds ?? [])])]);
	const freeNodes = $derived(
		(session.status?.nodes ?? []).filter((n) => !(form?.nodes ?? []).some((x) => x.node === n))
	);

	$effect(() => {
		void load();
		void loadLog();
	});

	/**
	 * Nadjačanja iz `overrides` (kako su zapisana); bez njih iz spojenih pragova, gdje polje jednako globalnom znači
	 * „prati globalni“.
	 */
	function toForm(c: MonitoringConfig, raw?: Record<string, NodeOverride>): Form {
		const n = c.notifications;
		const fromMerged = (x: Thresholds): Record<ThKey, number | null> =>
			Object.fromEntries(TH_KEYS.map((k) => [k, x[k] === c.thresholds[k] ? null : x[k]])) as Record<
				ThKey,
				number | null
			>;
		return {
			thresholds: { ...c.thresholds },
			nodes: Object.entries(c.nodes ?? {})
				.sort(([a], [b]) => a.localeCompare(b))
				.map(([node, x]) => ({ node, o: raw?.[node] ? { ...raw[node] } : fromMerged(x) })),
			minSeverity: n.minSeverity,
			kinds: [...n.kinds],
			repeatHours: n.repeatHours,
			resolved: n.resolved,
			emailOn: !!n.email,
			host: n.email?.host ?? '',
			port: n.email?.port ?? 587,
			security: n.email?.security ?? 'starttls',
			user: n.email?.user ?? '',
			from: n.email?.from ?? '',
			to: (n.email?.to ?? []).join(', '),
			webhookFormat: n.webhook?.format ?? 'generic',
			allowHosts: n.allowHosts.join('\n')
		};
	}

	/** polje nadjačanja: broj ili null (prazno ili neispravno prati globalni prag) */
	function overrideValue(v: unknown): number | null {
		if (v === '' || v == null) return null;
		const n = typeof v === 'number' ? v : Number(v);
		return Number.isFinite(n) ? Math.round(n) : null;
	}

	function overrides(f: Form): Record<string, NodeOverride> {
		return Object.fromEntries(
			f.nodes.map((x) => [x.node, Object.fromEntries(TH_KEYS.map((k) => [k, overrideValue(x.o[k])])) as NodeOverride])
		);
	}

	/** spojeni pragovi noda (za provjeru): prazno polje preuzima globalnu vrijednost */
	function withFallback(o: Record<ThKey, unknown>, g: Thresholds): Thresholds {
		const pick = (v: unknown, d: number) => {
			const n = typeof v === 'number' ? v : Number(v);
			return v === '' || v == null || !Number.isFinite(n) ? d : Math.round(n);
		};
		return {
			cpu: pick(o.cpu, g.cpu),
			mem: pick(o.mem, g.mem),
			disk: pick(o.disk, g.disk),
			diskCritical: pick(o.diskCritical, g.diskCritical),
			cpuWindowMinutes: pick(o.cpuWindowMinutes, g.cpuWindowMinutes)
		};
	}

	function toConfig(f: Form): MonitoringConfig {
		const list = (s: string) =>
			s
				.split(/[\s,]+/)
				.map((x) => x.trim())
				.filter(Boolean);
		return {
			thresholds: { ...f.thresholds },
			nodes: Object.fromEntries(f.nodes.map((x) => [x.node, withFallback(x.o, f.thresholds)])),
			notifications: {
				minSeverity: f.minSeverity,
				kinds: [...f.kinds],
				repeatHours: Number(f.repeatHours),
				resolved: f.resolved,
				email: f.emailOn
					? {
							host: f.host.trim(),
							port: Number(f.port),
							security: f.security,
							user: f.user.trim() || null,
							from: f.from.trim(),
							to: list(f.to)
						}
					: null,
				// oblik webhooka samo kad URL postoji ili se upisuje (bez URL-a se ne zapisuje)
				webhook: webhookUrl || (view?.secrets.webhookUrl && !delUrl) ? { format: f.webhookFormat } : null,
				allowHosts: list(f.allowHosts)
			}
		};
	}

	async function load() {
		try {
			const v = await api.monitoring();
			view = v;
			form = toForm(v.config, v.overrides);
		} catch (e) {
			error = describe(e);
		}
	}

	async function loadLog() {
		try {
			log = await api.monitoringLog();
		} catch {
			log = [];
		}
	}

	/** spremanje koje briše tajnu, gasi obavijesti ili isključuje e-poštu traži potvrdu */
	function requestSave() {
		if (!form || !view) return;
		const reasons: string[] = [];
		if (delPassword) reasons.push(t('nadzor.potvrdaLozinka'));
		if (delUrl) reasons.push(t('nadzor.potvrdaWebhook'));
		if (delSecret) reasons.push(t('nadzor.potvrdaTajna'));
		if (form.minSeverity === 'off' && view.config.notifications.minSeverity !== 'off')
			reasons.push(t('nadzor.potvrdaIskljuceno'));
		if (!form.emailOn && view.config.notifications.email) reasons.push(t('nadzor.potvrdaEmail'));
		if (view.error) reasons.push(t('nadzor.potvrdaNeispravno'));
		if (reasons.length) confirmSave = t('nadzor.potvrda', { razlozi: reasons.join(' ') });
		else void save();
	}

	const secret = (value: string, del: boolean): string | null => (del ? '' : value === '' ? null : value);

	async function save() {
		confirmSave = null;
		if (!form || !view) return;
		busy = true;
		error = null;
		message = null;
		conflict = false;
		fieldErr = {};
		try {
			const r = await api.saveMonitoring({
				config: toConfig(form),
				smtpPassword: secret(smtpPassword, delPassword),
				webhookUrl: secret(webhookUrl, delUrl),
				webhookSecret: secret(webhookSecret, delSecret),
				expectedHead: view.head,
				overrides: overrides(form)
			});
			message = t('nadzor.spremljeno', { commit: short(r.commit) });
			toast(message);
			delPassword = delUrl = delSecret = false;
			await load();
		} catch (e) {
			if (e instanceof ConflictError) conflict = true;
			else if (e instanceof ValidationError && e.violations.length) {
				const rest: string[] = [];
				for (const v of e.violations) {
					const f =
						v.code === 'NOTIFY_PASSWORD_REQUIRED'
							? 'password'
							: v.code === 'NOTIFY_TARGET_NOT_ALLOWED'
								? targetField(v.message, form.emailOn ? form.host : null, webhookUrl || view.secrets.webhookHost)
								: null;
					if (f) fieldErr = { ...fieldErr, [f]: v.message };
					else rest.push(v.message);
				}
				if (rest.length) error = t('greska.opcenito', { poruka: rest.join('; ') });
			} else error = describe(e);
		} finally {
			// tajne se nikad ne prikazuju i ne ostaju u stanju stranice
			smtpPassword = '';
			webhookUrl = '';
			webhookSecret = '';
			busy = false;
		}
	}

	/** nakon 409: novi HEAD i stanje tajni, obrazac ostaje kakav je */
	async function reloadHead() {
		try {
			view = await api.monitoring();
			conflict = false;
		} catch (e) {
			error = describe(e);
		}
	}

	function deleteAllSecrets() {
		delPassword = true;
		delUrl = true;
		delSecret = true;
	}

	async function test(channel: 'email' | 'webhook') {
		busy = true;
		try {
			const r = await api.testNotify(channel);
			testResult = {
				...testResult,
				[channel]: {
					ok: r.ok,
					text: r.ok ? t('nadzor.probaUspjela') : t('nadzor.probaNeuspjela', { greska: r.error ?? '?' })
				}
			};
		} catch (e) {
			const text = e instanceof ThrottledError ? t('nadzor.probaPrecesto') : describe(e);
			testResult = { ...testResult, [channel]: { ok: false, text } };
		} finally {
			busy = false;
			void loadLog();
		}
	}

	function toggleKind(k: string, on: boolean) {
		if (!form) return;
		form.kinds = on ? [...form.kinds, k] : form.kinds.filter((x) => x !== k);
	}

	function addOverride() {
		if (!form || !addNode) return;
		const empty = Object.fromEntries(TH_KEYS.map((k) => [k, null])) as Record<ThKey, null>;
		form.nodes = [...form.nodes, { node: addNode, o: empty }].sort((a, b) =>
			a.node.localeCompare(b.node)
		);
		addNode = '';
	}
</script>

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}
{#if view?.error}<div class="note msg" role="alert">{t('nadzor.neispravno', { greska: view.error })}</div>{/if}
{#if view?.secrets.error}<div class="note bad msg" role="alert">{t('nadzor.tajneNedostupne', { greska: view.secrets.error })}</div>{/if}
{#if conflict}
	<div class="note bad msg conflict" role="alert">
		<span>{t('nadzor.konflikt')}</span>
		<Btn onclick={reloadHead}>{t('nadzor.ucitajPonovno')}</Btn>
	</div>
{/if}

{#if form && view}
	<div class="stack">
		<Panel legend={t('nadzor.pragovi')}>
			<p class="mu desc">{t('nadzor.pragoviOpis')}</p>
			<div class="sliders">
				{#each [['cpu', 'nadzor.cpu'], ['mem', 'nadzor.ram'], ['disk', 'nadzor.disk'], ['diskCritical', 'nadzor.diskKriticno']] as const as [k, label] (k)}
					<div class="sl">
						<span class="lbl">{t(label)}</span>
						<Slider
							bind:value={form.thresholds[k]}
							min={1}
							max={100}
							label="{form.thresholds[k]} %"
							ariaLabel={t(label)}
							disabled={ro}
						/>
					</div>
				{/each}
				<div class="sl">
					<span class="lbl">{t('nadzor.prozor')}</span>
					<Slider
						bind:value={form.thresholds.cpuWindowMinutes}
						min={1}
						max={60}
						label="{form.thresholds.cpuWindowMinutes} min"
						ariaLabel={t('nadzor.prozor')}
						disabled={ro}
					/>
				</div>
			</div>
			{#if diskInvalid}
				<p class="err" data-testid="disk-invalid">{t('nadzor.kriticnoIspod')}</p>
			{/if}

			<h3 class="s">{t('nadzor.poNodeu')}</h3>
			{#if form.nodes.length}
				<table class="tight">
					<thead>
						<tr>
							<th>{t('nadzor.node')}</th>
							<th>{t('nadzor.cpu')}</th>
							<th>{t('nadzor.ram')}</th>
							<th>{t('nadzor.disk')}</th>
							<th>{t('nadzor.diskKriticno')}</th>
							<th>{t('nadzor.prozor')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each form.nodes as o (o.node)}
							<tr>
								<td><b>{o.node}</b></td>
								{#each TH_KEYS as k (k)}
									<td>
										<input
											type="number"
											class="num"
											min="1"
											max={k === 'cpuWindowMinutes' ? 60 : 100}
											bind:value={o.o[k]}
											placeholder={t('nadzor.globalno', { v: form.thresholds[k] })}
											aria-label="{o.node}: {t(TH_LABEL[k])}"
											disabled={ro}
										/>
									</td>
								{/each}
								<td>
									<Btn disabled={ro} onclick={() => form && (form.nodes = form.nodes.filter((x) => x.node !== o.node))}
										>{t('nadzor.ukloni')}</Btn
									>
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{:else}
				<p class="mu">{t('nadzor.bezNadjacavanja')}</p>
			{/if}
			{#if freeNodes.length}
				<div class="btns add">
					<select bind:value={addNode} aria-label={t('nadzor.dodajNode')} disabled={ro}>
						<option value="">{t('nadzor.odaberiNode')}</option>
						{#each freeNodes as n (n)}<option value={n}>{n}</option>{/each}
					</select>
					<Btn disabled={ro || !addNode} onclick={addOverride}>{t('nadzor.dodajNode')}</Btn>
				</div>
			{/if}
		</Panel>

		<Panel legend={t('nadzor.obavijesti')}>
			<p class="mu desc">{t('nadzor.obavijestiPrimatelji')}</p>
			<div class="field">
				<label for="sev">{t('nadzor.tezina')}<small>{t('nadzor.tezinaOpis')}</small></label>
				<select id="sev" aria-label={t('nadzor.tezina')} bind:value={form.minSeverity} disabled={ro}>
					<option value="error">{t('nadzor.tezinaError')}</option>
					<option value="warn">{t('nadzor.tezinaWarn')}</option>
					<option value="off">{t('nadzor.tezinaOff')}</option>
				</select>
			</div>
			<div class="field">
				<span class="flabel">{t('nadzor.vrste')}<small>{t('nadzor.vrsteOpis')}</small></span>
				<div class="kinds">
					{#each allKinds as k (k)}
						<label class="check">
							<input
								type="checkbox"
								checked={form.kinds.includes(k)}
								disabled={ro}
								onchange={(e) => toggleKind(k, (e.currentTarget as HTMLInputElement).checked)}
							/>
							<code>{k}</code>
						</label>
					{/each}
				</div>
			</div>
			<div class="field">
				<label for="rep">{t('nadzor.podsjetnik')}<small>{t('nadzor.podsjetnikOpis')}</small></label>
				<input id="rep" aria-label={t('nadzor.podsjetnik')} type="number" class="num" min="0" max="720" bind:value={form.repeatHours} disabled={ro} />
			</div>
			<div class="field">
				<span class="flabel">{t('nadzor.rijeseno')}</span>
				<label class="check"
					><input type="checkbox" bind:checked={form.resolved} disabled={ro} /> {t('nadzor.rijesenoOpis')}</label
				>
			</div>
		</Panel>

		<div class="g2">
			<Panel legend={t('nadzor.email')}>
				<label class="check top"
					><input type="checkbox" bind:checked={form.emailOn} disabled={ro} /> {t('nadzor.emailUkljuci')}</label
				>
				{#if form.emailOn}
					<div class="field">
						<label for="host">{t('nadzor.smtpHost')}</label>
						<div>
							<input id="host" type="text" spellcheck="false" bind:value={form.host} disabled={ro} />
							{#if fieldErr.email}<p class="err" data-testid="err-email-host">{fieldErr.email}</p>{/if}
						</div>
					</div>
					<div class="field">
						<label for="port">{t('nadzor.smtpPort')}</label>
						<input id="port" type="number" class="num" bind:value={form.port} disabled={ro} />
					</div>
					<div class="field">
						<label for="sec">{t('nadzor.smtpSigurnost')}</label>
						<select id="sec" bind:value={form.security} disabled={ro}>
							<option value="starttls">STARTTLS</option>
							<option value="tls">TLS</option>
							<option value="none">{t('nadzor.bezTls')}</option>
						</select>
					</div>
					<div class="field">
						<label for="user">{t('nadzor.smtpKorisnik')}</label>
						<input id="user" type="text" spellcheck="false" autocomplete="off" bind:value={form.user} disabled={ro} />
					</div>
					<div class="field">
						<label for="pass">{t('nadzor.smtpLozinka')}</label>
						<div>
							<input
								id="pass"
								type="password"
								autocomplete="new-password"
								bind:value={smtpPassword}
								disabled={ro || delPassword}
								placeholder={view.secrets.smtpPassword ? t('nadzor.bezPromjene') : ''}
							/>
							<small class="mu" data-testid="smtp-password-state"
								>{view.secrets.smtpPassword ? t('nadzor.postavljeno') : t('nadzor.nijePostavljeno')}</small
							>
							{#if canDelete(view.secrets.smtpPassword)}
								<label class="check small"
									><input type="checkbox" bind:checked={delPassword} disabled={ro} aria-label={t('nadzor.obrisiLozinku')} />
									{t('nadzor.obrisiLozinku')}</label
								>
							{/if}
							{#if fieldErr.password}<p class="err">{fieldErr.password}</p>{/if}
						</div>
					</div>
					<div class="field">
						<label for="from">{t('nadzor.od')}</label>
						<input id="from" type="text" spellcheck="false" bind:value={form.from} disabled={ro} />
					</div>
					<div class="field">
						<label for="to">{t('nadzor.primatelji')}<small>{t('nadzor.primateljiOpis')}</small></label>
						<input id="to" aria-label={t('nadzor.primatelji')} type="text" spellcheck="false" bind:value={form.to} disabled={ro} />
					</div>
				{/if}
				<div class="btns test">
					<Btn disabled={ro || busy} onclick={() => test('email')}>{t('nadzor.probniEmail')}</Btn>
					<small class="mu">{t('nadzor.probaSpremljeno')}</small>
					{#if testResult.email}<span class:ok-t={testResult.email.ok} class:bad-t={!testResult.email.ok} role="status"
							>{testResult.email.text}</span
						>{/if}
				</div>
			</Panel>

			<Panel legend={t('nadzor.webhook')}>
				<div class="field">
					<label for="wurl">{t('nadzor.webhookUrl')}</label>
					<div>
						<input
							id="wurl"
							type="password"
							autocomplete="new-password"
							spellcheck="false"
							bind:value={webhookUrl}
							disabled={ro || delUrl}
							placeholder={view.secrets.webhookUrl ? t('nadzor.bezPromjene') : 'https://…'}
						/>
						<small class="mu" data-testid="webhook-url-state"
							>{view.secrets.webhookUrl
								? t('nadzor.webhookHost', { host: view.secrets.webhookHost ?? '?' })
								: t('nadzor.nijePostavljeno')}</small
						>
						{#if canDelete(view.secrets.webhookUrl)}
							<label class="check small"
								><input type="checkbox" bind:checked={delUrl} disabled={ro} aria-label={t('nadzor.obrisiWebhook')} />
								{t('nadzor.obrisiWebhook')}</label
							>
						{/if}
						{#if fieldErr.webhook}<p class="err" data-testid="err-webhook-url">{fieldErr.webhook}</p>{/if}
					</div>
				</div>
				<div class="field">
					<label for="wfmt">{t('nadzor.webhookFormat')}</label>
					<select id="wfmt" bind:value={form.webhookFormat} disabled={ro}>
						<option value="generic">{t('nadzor.formatGeneric')}</option>
						<option value="text">{t('nadzor.formatText')}</option>
					</select>
				</div>
				<div class="field">
					<label for="wsec">{t('nadzor.webhookTajna')}<small>{t('nadzor.webhookTajnaOpis')}</small></label>
					<div>
						<input
							id="wsec"
							aria-label={t('nadzor.webhookTajna')}
							type="password"
							autocomplete="new-password"
							bind:value={webhookSecret}
							disabled={ro || delSecret}
							placeholder={view.secrets.webhookSecret ? t('nadzor.bezPromjene') : ''}
						/>
						<small class="mu" data-testid="webhook-secret-state"
							>{view.secrets.webhookSecret ? t('nadzor.postavljeno') : t('nadzor.nijePostavljeno')}</small
						>
						{#if canDelete(view.secrets.webhookSecret)}
							<label class="check small"
								><input type="checkbox" bind:checked={delSecret} disabled={ro} aria-label={t('nadzor.obrisiTajnu')} />
								{t('nadzor.obrisiTajnu')}</label
							>
						{/if}
					</div>
				</div>
				<div class="btns test">
					<Btn disabled={ro || busy} onclick={() => test('webhook')}>{t('nadzor.probniWebhook')}</Btn>
					<small class="mu">{t('nadzor.probaSpremljeno')}</small>
					{#if testResult.webhook}<span
							class:ok-t={testResult.webhook.ok}
							class:bad-t={!testResult.webhook.ok}
							role="status">{testResult.webhook.text}</span
						>{/if}
				</div>
			</Panel>
		</div>

		<Panel legend={t('nadzor.interni')}>
			<p class="mu desc">{t('nadzor.interniOpis')}</p>
			<textarea rows="3" spellcheck="false" bind:value={form.allowHosts} aria-label={t('nadzor.interni')} disabled={ro}
			></textarea>
		</Panel>

		<div class="btns">
			<Btn variant="primary" disabled={ro || busy || diskInvalid} onclick={requestSave}>{t('nadzor.spremi')}</Btn>
			{#if view.secrets.smtpPassword || view.secrets.webhookUrl || view.secrets.webhookSecret || view.secrets.error}
				<Btn variant="danger" disabled={ro || busy} onclick={deleteAllSecrets}>{t('nadzor.obrisiSve')}</Btn>
			{/if}
			<span class="mu">{t('nadzor.spremiOpis')}</span>
		</div>

		<Panel legend={t('nadzor.zadnjaSlanja')}>
			{#if log.length === 0}
				<p class="mu">{t('nadzor.nemaSlanja')}</p>
			{:else}
				<table class="tight" data-testid="notify-log">
					<thead>
						<tr>
							<th>{t('nadzor.vrijeme')}</th>
							<th>{t('nadzor.kanal')}</th>
							<th>{t('nadzor.dogadaj')}</th>
							<th>{t('nadzor.stavki')}</th>
							<th>{t('nadzor.ishod')}</th>
						</tr>
					</thead>
					<tbody>
						{#each log as r (r.id)}
							<tr>
								<td>{when(new Date(r.ts * 1000).toISOString())}</td>
								<td>{r.channel}</td>
								<td>{r.event}</td>
								<td>{r.items}</td>
								<td class:ok-t={r.ok} class:bad-t={!r.ok}>{r.ok ? t('nadzor.poslano') : (r.error ?? t('nadzor.neuspjelo'))}</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
		</Panel>
	</div>
{:else if !error}
	<p class="mu">{t('nadzor.ucitavam')}</p>
{/if}

<Confirm
	open={confirmSave !== null}
	message={confirmSave ?? ''}
	confirmLabel={t('nadzor.spremiDa')}
	onconfirm={() => void save()}
	oncancel={() => (confirmSave = null)}
/>

<style>
	.msg {
		margin-bottom: 16px;
	}

	.conflict {
		display: flex;
		gap: 14px;
		align-items: center;
		justify-content: space-between;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.sliders {
		display: grid;
		grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
		gap: 18px 28px;
		margin-bottom: 18px;
	}

	.sl .lbl {
		display: block;
		font-weight: 500;
		font-size: 13px;
		margin-bottom: 4px;
	}

	h3.s {
		font-size: 14px;
		margin: 14px 0 8px;
	}

	.num {
		width: 80px;
	}

	.add {
		margin-top: 12px;
	}

	.add select {
		width: auto;
	}

	.flabel {
		font-weight: 500;
	}

	.flabel small {
		display: block;
		font-weight: 400;
		color: var(--mu);
		font-size: 12px;
	}

	.kinds {
		display: flex;
		flex-wrap: wrap;
		gap: 6px 16px;
	}

	.check {
		display: inline-flex;
		gap: 6px;
		align-items: center;
		cursor: pointer;
		font-size: 13px;
	}

	.check.small {
		font-size: 12px;
		margin-inline-start: 10px;
	}

	.check.top {
		margin-bottom: 8px;
	}

	.test {
		margin-top: 14px;
	}

	textarea {
		width: 100%;
	}
</style>
