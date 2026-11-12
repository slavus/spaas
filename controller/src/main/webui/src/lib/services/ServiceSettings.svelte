<script lang="ts">
	import { untrack } from 'svelte';
	import { can, canAnyService, canCluster, viewingAs } from '../access';
	import {
		api,
		ConflictError,
		type ContainerInfo,
		type NodeSummary,
		type SaveResponse,
		type ServiceDetail
	} from '../api';
	import { t } from '../i18n/t';
	import SaveFeedback from '../SaveFeedback.svelte';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import Deny from '../ui/Deny.svelte';
	import Slider from '../ui/Slider.svelte';
	import DnsWarning from './DnsWarning.svelte';
	import ServiceDelete from './ServiceDelete.svelte';
	import ServiceMove from './ServiceMove.svelte';
	import {
		domainError,
		draftDomain,
		initialSettings,
		l4PortsChanged,
		l4RowError,
		limitBounds,
		rebaseSettings,
		switchDomainMode,
		routeChanged,
		settingsChanged,
		settingsRequest,
		validPort,
		type SettingsDraft
	} from './settings';

	/**
	 * Kartica Postavke usklađenog servisa: domena, izloženi kontejner i limiti po kontejneru. Sprema se kroz
	 * PUT /settings (app.yml i limiti u composeu, jedan commit s primjenom); promjena rute traži potvrdu.
	 */
	interface Props {
		service: string;
		detail: ServiceDetail;
		containers: ContainerInfo[];
		baseDomain: string;
		/** nakon spremanja ili ponovnog učitavanja: svježi detalj servisa (novi HEAD, compose) */
		onsaved: (fresh: ServiceDetail) => void;
	}

	let { service, detail, containers, baseDomain, onsaved }: Props = $props();

	let node = $state<NodeSummary | null>(null);
	// osnova je detalj pri otvaranju kartice (roditelj je ključa po servisu); nakon spremanja osnova je spremljeni nacrt
	let initial = $state<SettingsDraft>(untrack(() => initialSettings(detail, containers, baseDomain)));
	let draft = $state<SettingsDraft>(untrack(() => initialSettings(detail, containers, baseDomain)));
	let head = $state(untrack(() => detail.head));

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);
	let confirmRoute = $state(false);
	/** potvrda kad spremanje mijenja skup L4 portova (Caddy se rekreira) */
	let confirmL4 = $state<string | null>(null);

	const dirty = $derived(settingsChanged(draft, initial));
	const l4Errors = $derived(draft.l4.map((r) => l4RowError(r)));
	const l4Ok = $derived(l4Errors.every((e) => e === null));
	/** host port L4 zapisa na ne-edge nodeu (iz app.yml), po portu i protokolu */
	const hostPorts = $derived(
		Object.fromEntries((detail.spec.l4 ?? []).map((l) => [`${l.port}/${l.protocol}`, l.hostPort ?? null]))
	);

	function addL4() {
		draft.l4 = [
			...draft.l4,
			{ port: 0, protocol: 'tcp', container: draft.container || containers[0]?.name || '', containerPort: 0, tls: 'none', sni: '' }
		];
	}

	function removeL4(i: number) {
		draft.l4 = draft.l4.filter((_, j) => j !== i);
	}

	/** Nakon potvrde rute: potvrda promjene L4 portova ili spremanje. */
	function afterRouteConfirm() {
		confirmRoute = false;
		const c = l4PortsChanged(draft, initial);
		if (c.added.length || c.removed.length) {
			confirmL4 = t('l4.potvrdaRekreacije', {
				promjena: [...c.added.map((k) => `+${k}`), ...c.removed.map((k) => `−${k}`)].join(', ')
			});
		} else {
			save();
		}
	}
	const portOk = $derived(validPort(draft.port));
	const domainErr = $derived(domainError(draft));
	/** DNS se provjerava za domenu koja se sprema, i za postojeću vlastitu (možda još ne pokazuje na edge) */
	const routeDomain = $derived(
		draftDomain(draft) !== draftDomain(initial) || draft.custom ? draftDomain(draft) : null
	);
	const bounds = $derived(
		Object.fromEntries(Object.entries(initial.limits).map(([c, l]) => [c, limitBounds(node, l)]))
	);
	const known = $derived(Object.values(bounds).every((b) => b.known));

	$effect(() => {
		loadNode(detail.spec.node);
	});

	/** domena, izloženi kontejner i limiti traže `svc.deploy`; bez njega (i u „prikaži kao“) samo za čitanje */
	const allowed = $derived(can(session.me, 'svc.deploy', service));
	const locked = $derived(!allowed || viewingAs(session.me));
	/**
	 * Tim je opseg dodjela: promjena traži `svc.access` na servisu i `svc.create` u novom timu (na klasteru ili oznaci
	 * tima); servis bez tima samo uz `svc.create` na klasteru. Bez toga kontroler spremanje uvijek odbija.
	 */
	const teamAllowed = $derived(can(session.me, 'svc.access', service) && canAnyService(session.me, 'svc.create'));
	/** `svc.create` na klasteru: bilo koji tim (i bez tima); inače samo timovi iz dodjela i trenutni */
	const anyTeam = $derived(canCluster(session.me, 'svc.create'));
	const teamChoices = $derived(
		[...new Set([...(session.me?.createTeams ?? []), ...(initial.team ? [initial.team] : [])])].sort()
	);

	async function loadNode(name: string) {
		// popis nodeova traži node.view; bez njega klizači koriste procjenu
		if (!canCluster(session.me, 'node.view')) {
			node = null;
			return;
		}
		try {
			node = (await api.nodes()).find((n) => n.name === name) ?? null;
		} catch {
			node = null; // bez noda klizači koriste procjenu, a kontroler provjerava donju granicu
		}
	}

	function onsave() {
		if (routeChanged(draft, initial)) confirmRoute = true;
		else afterRouteConfirm();
	}

	async function save() {
		confirmRoute = false;
		confirmL4 = null;
		busy = true;
		result = null;
		saveError = null;
		try {
			result = await api.saveSettings(service, settingsRequest(draft, initial, baseDomain, head));
		} catch (e) {
			saveError = e;
			busy = false;
			return;
		}
		// spremljeno je; nacrt postaje nova osnova, a commit spremanja novi HEAD i kad ponovno učitavanje ne uspije
		// (inače bi sljedeće spremanje dobilo 409 i ponovno poslalo već spremljenu razliku)
		initial = structuredClone($state.snapshot(draft));
		if (result.commit) head = result.commit;
		try {
			const fresh = await api.service(service);
			head = fresh.head;
			onsaved(fresh);
		} catch {
			// detalj će se osvježiti pri sljedećem učitavanju
		} finally {
			busy = false;
		}
	}

	/**
	 * Nakon 409: nova verzija iz gita postaje osnova; polja koja korisnik nije dirao uzimaju nove vrijednosti, a
	 * njegove izmjene ostaju (spremanje šalje razliku prema novoj osnovi).
	 */
	async function reloadAfterConflict() {
		busy = true;
		try {
			const [fresh, all] = await Promise.all([api.service(service), api.services()]);
			const cs = all.find((s) => s.name === service)?.containers ?? containers;
			const next = initialSettings(fresh, cs, baseDomain);
			draft = rebaseSettings($state.snapshot(draft) as SettingsDraft, $state.snapshot(initial) as SettingsDraft, next);
			initial = next;
			head = fresh.head;
			saveError = null;
			result = null;
			onsaved(fresh);
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	const cpuLabel = (n: number) => t('servisPostavke.cpuOznaka', { n: String(Math.round(n * 100) / 100).replace('.', ',') });
</script>

<div class="gm">
	<fieldset class="bare" disabled={locked}>
		<div class="field">
			<span class="flabel">{t('servisPostavke.domena')}<small>{t('servisPostavke.domenaOpis')}</small></span>
			<div class="dom">
				<div class="inl">
					<input
						type="text"
						aria-label={t('servisPostavke.domena')}
						placeholder={t('servisPostavke.bezDomene')}
						bind:value={draft.domainInput}
					/>
					{#if baseDomain && !draft.custom}<span class="mu">.{baseDomain}</span>{/if}
				</div>
				<label class="check">
					<input
						type="checkbox"
						checked={draft.custom}
						onchange={(e) => (draft = switchDomainMode(draft, e.currentTarget.checked))}
					/>
					<span>{t('servisPostavke.vlastita')}</span>
				</label>
				{#if draft.custom}<p class="mu small">{t('servisPostavke.vlastitaOpis', { baza: baseDomain })}</p>{/if}
				{#if domainErr}
					<div class="note bad" role="alert">{t(domainErr, { baza: baseDomain })}</div>
				{:else}
					<DnsWarning domain={routeDomain} />
				{/if}
			</div>
		</div>
		<div class="field">
			<label for="set-team">{t('servisPostavke.tim')}<small>{t('servisPostavke.timOpis')}</small></label>
			<div>
				{#if anyTeam || !teamAllowed}
					<input
						id="set-team"
						type="text"
						autocomplete="off"
						placeholder={t('servisPostavke.bezTima')}
						disabled={!teamAllowed}
						bind:value={draft.team}
					/>
				{:else}
					<select id="set-team" bind:value={draft.team}>
						{#if !initial.team}<option value="">{t('servisPostavke.bezTima')}</option>{/if}
						{#each teamChoices as tm (tm)}<option value={tm}>{tm}</option>{/each}
					</select>
				{/if}
				{#if !teamAllowed}<p class="mu small">{t('servisPostavke.timBezPrava')}</p>{/if}
			</div>
		</div>
		<div class="field">
			<label for="set-expose">{t('servisPostavke.izlozeni')}</label>
			<div class="inl">
				<select id="set-expose" bind:value={draft.container}>
					{#each containers as c (c.name)}
						<option value={c.name}>{c.name}</option>
					{/each}
				</select>
				<input
					class="port"
					type="number"
					min="1"
					max="65535"
					aria-label={t('servisPostavke.port')}
					bind:value={draft.port}
				/>
			</div>
		</div>
		{#if !portOk}<div class="note bad" role="alert">{t('servisPostavke.portNeispravan')}</div>{/if}
		{#each containers as c (c.name)}
			{#if draft.limits[c.name] && bounds[c.name]}
				<div class="field">
					<span class="flabel">{c.name}<small>{t('servisPostavke.limiti')}</small></span>
					<div class="g2 sliders">
						<Slider
							bind:value={draft.limits[c.name].cpus}
							min={bounds[c.name].cpus.min}
							max={bounds[c.name].cpus.max}
							step={bounds[c.name].cpus.step}
							label={cpuLabel(draft.limits[c.name].cpus)}
							ariaLabel={t('servisPostavke.cpuZa', { kontejner: c.name })}
						/>
						<Slider
							bind:value={draft.limits[c.name].memoryMb}
							min={bounds[c.name].memoryMb.min}
							max={bounds[c.name].memoryMb.max}
							step={bounds[c.name].memoryMb.step}
							label={t('servisPostavke.memorijaOznaka', { n: draft.limits[c.name].memoryMb })}
							ariaLabel={t('servisPostavke.memorijaZa', { kontejner: c.name })}
						/>
					</div>
				</div>
			{/if}
		{/each}
		<div class="field l4">
			<span class="flabel">{t('servisPostavke.l4')}<small>{t('servisPostavke.l4Opis')}</small></span>
			<div class="l4rows">
				{#if draft.l4.length === 0}<p class="mu small">{t('servisPostavke.l4Prazno')}</p>{/if}
				{#each draft.l4 as row, i (i)}
					<div class="l4row">
						<div class="inl">
							<input
								class="port"
								type="number"
								min="1"
								max="65535"
								aria-label={t('l4.port')}
								placeholder={t('l4.port')}
								bind:value={row.port}
							/>
							<select aria-label={t('l4.protokol')} bind:value={row.protocol}>
								<option value="tcp">TCP</option>
								<option value="udp">UDP</option>
							</select>
							<span class="mu">→</span>
							<select aria-label={t('servisPostavke.l4Kontejner')} bind:value={row.container}>
								{#each containers as c (c.name)}
									<option value={c.name}>{c.name}</option>
								{/each}
							</select>
							<input
								class="port"
								type="number"
								min="1"
								max="65535"
								aria-label={t('servisPostavke.l4PortKontejnera')}
								placeholder={t('servisPostavke.l4PortKontejnera')}
								bind:value={row.containerPort}
							/>
							<button type="button" class="link" onclick={() => removeL4(i)}>{t('servisPostavke.l4Ukloni')}</button>
						</div>
						{#if row.protocol === 'tcp'}
							<div class="inl">
								<select aria-label={t('l4.tls')} bind:value={row.tls}>
									<option value="none">{t('l4.tls_none')}</option>
									<option value="terminate">{t('l4.tls_terminate')}</option>
									<option value="passthrough">{t('l4.tls_passthrough')}</option>
								</select>
								{#if row.tls !== 'none'}
									<input type="text" aria-label={t('l4.sni')} placeholder={t('l4.sni')} bind:value={row.sni} />
								{/if}
							</div>
						{/if}
						{#if hostPorts[`${row.port}/${row.protocol}`]}
							<p class="mu small">{t('servisPostavke.l4HostPort', { port: hostPorts[`${row.port}/${row.protocol}`] ?? '' })}</p>
						{/if}
						{#if l4Errors[i] && row.port}<div class="note bad" role="alert">{t(l4Errors[i] ?? '')}</div>{/if}
					</div>
				{/each}
				<div><Btn onclick={addL4}>{t('servisPostavke.l4Dodaj')}</Btn></div>
				{#if node && !node.edge && (draft.l4.length > 0 || initial.l4.length > 0)}
					<div class="note small" data-testid="l4-komentari">{t('servisPostavke.l4Komentari')}</div>
				{/if}
				<div class="note info small">{t('l4.prekidUpozorenje')}</div>
			</div>
		</div>
		{#if allowed}
			<div class="btns actions">
				<Btn variant="primary" disabled={locked || busy || !dirty || !portOk || domainErr !== null || !l4Ok} onclick={onsave}
					>{busy ? t('servisPostavke.spremam') : t('servisPostavke.spremi')}</Btn
				>
			</div>
		{:else}
			<Deny perm="svc.deploy" />
		{/if}
	</fieldset>
	<div class="side">
		<div class="note info">{t('servisPostavke.opis')}</div>
		{#if node && known}
			<p class="mu small">
				{t('servisPostavke.raspon', {
					jezgre: node.hw?.cores ?? '',
					mem: node.hw?.memMb ?? node.memTotalMb ?? '',
					node: node.name
				})}
			</p>
		{:else}
			<p class="mu small">{t('servisPostavke.hwNepoznat', { node: detail.spec.node })}</p>
		{/if}
		<SaveFeedback {result} error={saveError} />
		{#if saveError instanceof ConflictError && !saveError.busy}
			<div><Btn onclick={reloadAfterConflict}>{t('servis.ucitajNovo')}</Btn></div>
		{/if}
		<ServiceMove {service} node={detail.spec.node} />
		<ServiceDelete {service} node={detail.spec.node} />
	</div>
</div>

<Confirm
	open={confirmRoute}
	message={t('servisPostavke.porukaRuta', { ime: service })}
	confirmLabel={t('servisPostavke.porukaRutaDa')}
	onconfirm={afterRouteConfirm}
	oncancel={() => (confirmRoute = false)}
/>

<Confirm
	open={confirmL4 !== null}
	message={confirmL4 ?? ''}
	confirmLabel={t('l4.potvrdaDa')}
	onconfirm={save}
	oncancel={() => (confirmL4 = null)}
/>

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	.inl {
		display: flex;
		align-items: center;
		gap: 8px;
	}

	.inl .port {
		width: 110px;
	}

	.dom {
		display: grid;
		gap: 8px;
	}

	.check {
		display: flex;
		align-items: center;
		gap: 6px;
		font-size: 12.5px;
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

	.sliders {
		gap: 18px;
	}

	.actions {
		margin-top: 18px;
	}

	.l4rows {
		display: grid;
		gap: 10px;
	}

	.l4row {
		display: grid;
		gap: 6px;
		padding-bottom: 8px;
		border-bottom: 1px solid var(--soft);
	}

	.side {
		display: grid;
		gap: 14px;
		align-content: start;
	}

	.small {
		font-size: 12.5px;
	}
</style>
