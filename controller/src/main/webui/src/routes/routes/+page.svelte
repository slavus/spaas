<script lang="ts">
	import { api, ConflictError, describe, type PeerView, type RouteView, type RoutesOverview } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { copyText } from '#lib/nodes/nodes.ts';
	import {
		createPeer,
		download,
		generateKeyPair,
		handshakeLabel,
		headersText,
		InputError,
		keepaliveValue,
		type KeyPair,
		keyGenSupported,
		parseHeaders,
		parseSubnets,
		probeLabel
	} from '#lib/routes.ts';
	import { l4Error, ownerChange } from '#lib/l4.ts';
	import type { L4Tls } from '#lib/api.ts';
	import { canCluster, viewingAs } from '#lib/access.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/**
	 * Vanjske rute kroz Caddy i WireGuard peerovi izvan klastera. Privatni ključ peera nastaje ovdje (WebCrypto X25519),
	 * prikazuje se jednom u wg0.conf uređaja i nikad ne ide na kontroler.
	 */
	let ov = $state<RoutesOverview | null>(null);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	let probes = $state<Record<string, string>>({});
	let confirm = $state<{ kind: 'route' | 'peer'; name: string; domain?: string } | null>(null);
	let keySupport = $state(true);

	interface RouteForm {
		editing: boolean;
		name: string;
		domain: string;
		upstream: string;
		via: 'direct' | 'wg';
		peer: string;
		allowPrivate: boolean;
		tlsSkipVerify: boolean;
		headers: string;
		auth: boolean;
		authUser: string;
		authPassword: string;
		snippet: string | null;
	}

	interface PeerForm {
		editing: boolean;
		name: string;
		key: 'generate' | 'paste' | 'keep';
		publicKey: string;
		existingKey: string;
		subnets: string;
		endpoint: string;
		/** input type=number daje broj; prazno polje je prazan tekst */
		keepalive: string | number | null;
		allowPublic: boolean;
		/** par generiran pri prvom pokušaju; nakon 409 se ponovno koristi (isti javni ključ) */
		pair: KeyPair | null;
	}

	interface L4Form {
		editing: boolean;
		name: string;
		protocol: 'tcp' | 'udp';
		/** tekst, provjera u l4Error (prazno ili „abc“ nije port) */
		listen: string | number;
		upstream: string;
		tls: L4Tls;
		sni: string;
		via: 'direct' | 'wg';
		peer: string;
		allowPrivate: boolean;
		snippet: string | null;
	}

	let routeForm = $state<RouteForm | null>(null);
	let peerForm = $state<PeerForm | null>(null);
	let l4Form = $state<L4Form | null>(null);
	/** spremanje ili brisanje koje mijenja skup L4 portova čeka potvrdu (rekreacija Caddyja) */
	let confirmPorts = $state<{ message: string; run: () => void } | null>(null);
	let confirmUpgrade = $state(false);

	const httpRoutes = $derived((ov?.routes ?? []).filter((r) => !r.kind || r.kind === 'http'));
	const external = $derived(ov?.externalCaddy === true);
	const l4Routes = $derived((ov?.routes ?? []).filter((r) => r.kind === 'tcp' || r.kind === 'udp'));
	/** L4 slušatelji servisa (app.yml l4), samo za pregled; uređuju se u Postavkama servisa */
	const serviceL4 = $derived((ov?.l4 ?? []).filter((l) => !l.owner.startsWith('route:')));
	/**
	 * samo kad je image na edgeu poznat (nepročitan edge nije razlog za nadogradnju): bez L4 modula je upozorenje, a
	 * noviji ili drugačiji image s L4 modulom samo napomena
	 */
	const imageNoL4 = $derived(
		ov?.caddyImage?.current != null && !ov.caddyImage.upToDate && ov.caddyImage.l4 !== true
	);
	const imageOther = $derived(ov?.caddyImage?.current != null && !ov.caddyImage.upToDate && ov.caddyImage.l4 === true);
	/** servisi čiji L4 zapisi (ili dio njih) nisu u Caddyfileu, s razlogom */
	const l4Excluded = $derived(Object.entries(ov?.l4Excluded ?? {}).sort(([a], [b]) => a.localeCompare(b)));
	const l4Port = $derived(l4Form ? Number(String(l4Form.listen).trim() || NaN) : NaN);
	const l4Err = $derived(
		l4Form ? l4Error({ port: l4Port, protocol: l4Form.protocol, tls: l4Form.tls, sni: l4Form.sni }) : null
	);
	/** wg0.conf s privatnim ključem: samo do zatvaranja ili napuštanja stranice */
	let created = $state<{ name: string; config: string } | null>(null);
	let copied = $state(false);

	const https = $derived(routeForm ? /^https:\/\//i.test(routeForm.upstream.trim()) : false);

	$effect(() => {
		load();
		keyGenSupported().then((ok) => (keySupport = ok));
	});

	async function load() {
		try {
			ov = await api.routes();
		} catch (e) {
			error = describe(e);
		}
	}

	function newRoute() {
		peerForm = null;
		l4Form = null;
		routeForm = {
			editing: false,
			name: '',
			domain: '',
			upstream: '',
			via: 'direct',
			peer: '',
			allowPrivate: false,
			tlsSkipVerify: false,
			headers: '',
			auth: false,
			authUser: '',
			authPassword: '',
			snippet: null
		};
	}

	function editRoute(r: RouteView) {
		peerForm = null;
		l4Form = null;
		routeForm = {
			editing: true,
			name: r.name,
			domain: r.domain ?? '',
			upstream: r.upstream,
			via: r.via,
			peer: r.peer ?? '',
			allowPrivate: r.allowPrivate,
			tlsSkipVerify: r.tlsSkipVerify,
			headers: headersText(r.headers),
			auth: r.basicAuthUser !== null,
			authUser: r.basicAuthUser ?? '',
			authPassword: '',
			snippet: r.snippet
		};
	}

	function newL4() {
		routeForm = null;
		peerForm = null;
		l4Form = {
			editing: false,
			name: '',
			protocol: 'tcp',
			listen: '',
			upstream: '',
			tls: 'none',
			sni: '',
			via: 'direct',
			peer: '',
			allowPrivate: false,
			snippet: null
		};
	}

	function editL4(r: RouteView) {
		routeForm = null;
		peerForm = null;
		l4Form = {
			editing: true,
			name: r.name,
			protocol: r.kind === 'udp' ? 'udp' : 'tcp',
			listen: r.listen ?? '',
			upstream: r.upstream,
			tls: r.tls ?? 'none',
			sni: r.sni ?? '',
			via: r.via,
			peer: r.peer ?? '',
			allowPrivate: r.allowPrivate,
			snippet: r.snippet
		};
	}

	/** Poruka potvrde kad se skup L4 portova mijenja (Caddy se rekreira), inače null. */
	function portChangeMessage(owner: string, next: string[]): string | null {
		const c = ownerChange(ov?.l4, (o) => o === owner, next);
		if (c.added.length === 0 && c.removed.length === 0) return null;
		const parts = [...c.added.map((k) => `+${k}`), ...c.removed.map((k) => `−${k}`)].join(', ');
		return t('l4.potvrdaRekreacije', { promjena: parts });
	}

	function onSaveL4() {
		const f = l4Form;
		if (!f || l4Err) return;
		const msg = portChangeMessage(`route:${f.name.trim()}`, [`${l4Port}/${f.protocol}`]);
		if (msg) confirmPorts = { message: msg, run: saveL4 };
		else saveL4();
	}

	async function saveL4() {
		confirmPorts = null;
		const f = l4Form;
		if (!f) return;
		start();
		try {
			const r = await api.saveRoute(f.name.trim(), {
				domain: null,
				upstream: f.upstream.trim(),
				tlsSkipVerify: false,
				via: f.via,
				peer: f.via === 'wg' ? f.peer || null : null,
				headers: null,
				basicAuth: null,
				allowPrivate: f.via === 'direct' && f.allowPrivate,
				expectedHead: ov?.head ?? null,
				kind: f.protocol,
				listen: l4Port,
				tls: f.protocol === 'udp' ? 'none' : f.tls,
				sni: f.tls === 'none' || f.protocol === 'udp' ? null : f.sni.trim() || null
			});
			outcome(r, 'rute.spremljeno');
			l4Form = null;
			await load();
		} catch (e) {
			await failed(e);
		} finally {
			busy = false;
		}
	}

	async function upgradeCaddy() {
		confirmUpgrade = false;
		start();
		try {
			const r = await api.upgradeCaddy();
			message = t('l4.nadogradnjaPokrenuta', { posao: short(r.jobId) });
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function newPeer() {
		routeForm = null;
		l4Form = null;
		peerForm = {
			editing: false,
			name: '',
			key: keySupport ? 'generate' : 'paste',
			publicKey: '',
			existingKey: '',
			subnets: '',
			endpoint: '',
			keepalive: 25,
			allowPublic: false,
			pair: null
		};
	}

	function editPeer(p: PeerView) {
		routeForm = null;
		l4Form = null;
		peerForm = {
			editing: true,
			name: p.name,
			key: 'keep',
			publicKey: '',
			existingKey: p.publicKey,
			subnets: p.subnets.join('\n'),
			endpoint: p.endpoint ?? '',
			keepalive: p.keepalive,
			allowPublic: p.allowPublic ?? false,
			pair: null
		};
	}

	function start() {
		busy = true;
		error = null;
		message = null;
	}

	function outcome(
		r: { commit: string; applied?: boolean; applyError: string | null; warnings?: string[] },
		ok: string
	) {
		const base = r.applyError
			? t('rute.nijePrimijenjeno', { commit: short(r.commit), greska: r.applyError })
			: t(ok, { commit: short(r.commit) });
		message = [base, ...(r.warnings ?? [])].join(' ');
	}

	/** Greška spremanja; 409 (HEAD se pomaknuo) učitava pregled ponovno, a otvoren obrazac ostaje s unosom. */
	async function failed(e: unknown) {
		error = e instanceof InputError ? e.message : describe(e);
		if (e instanceof ConflictError) {
			const shown = error;
			await load();
			error = shown;
		}
	}

	async function saveRoute() {
		const f = routeForm;
		if (!f) return;
		start();
		try {
			const r = await api.saveRoute(f.name.trim(), {
				domain: f.domain.trim(),
				upstream: f.upstream.trim(),
				tlsSkipVerify: https && f.tlsSkipVerify,
				via: f.via,
				peer: f.via === 'wg' ? f.peer || null : null,
				headers: parseHeaders(f.headers),
				basicAuth: f.auth ? { user: f.authUser.trim(), password: f.authPassword || null } : null,
				allowPrivate: f.via === 'direct' && f.allowPrivate,
				expectedHead: ov?.head ?? null
			});
			outcome(r, 'rute.spremljeno');
			routeForm = null;
			await load();
		} catch (e) {
			await failed(e);
		} finally {
			busy = false;
		}
	}

	async function savePeer() {
		const f = peerForm;
		if (!f) return;
		start();
		try {
			const input = {
				subnets: parseSubnets(f.subnets),
				endpoint: f.endpoint.trim() || null,
				keepalive: keepaliveValue(f.keepalive),
				allowPublic: f.allowPublic
			};
			if (f.key === 'keep') {
				const r = await api.savePeer(f.name.trim(), {
					publicKey: f.existingKey,
					...input,
					expectedHead: ov?.head ?? null
				});
				outcome(r, 'rute.spremljeno');
			} else {
				if (f.key === 'generate' && !f.pair) f.pair = await generateKeyPair();
				const r = await createPeer(
					f.name.trim(),
					input,
					ov?.head ?? null,
					f.key === 'paste' ? f.publicKey : undefined,
					f.key === 'generate' ? (f.pair ?? undefined) : undefined
				);
				created = { name: r.saved.peer.name, config: r.config };
				copied = false;
				outcome(r.saved, 'rute.spremljeno');
			}
			peerForm = null;
			await load();
		} catch (e) {
			await failed(e);
		} finally {
			busy = false;
		}
	}

	/** Brisanje L4 rute čiji port nestaje traži i potvrdu rekreacije Caddyja. */
	function confirmRemove() {
		const c = confirm;
		if (c?.kind === 'route') {
			const msg = portChangeMessage(`route:${c.name}`, []);
			if (msg) {
				confirmPorts = { message: msg, run: remove };
				return;
			}
		}
		remove();
	}

	async function remove() {
		confirmPorts = null;
		const c = confirm;
		confirm = null;
		if (!c) return;
		start();
		try {
			const r =
				c.kind === 'route'
					? await api.deleteRoute(c.name, ov?.head ?? null)
					: await api.deletePeer(c.name, ov?.head ?? null);
			outcome(r, 'rute.obrisano');
			await load();
		} catch (e) {
			await failed(e);
		} finally {
			busy = false;
		}
	}

	async function probe(name: string) {
		probes = { ...probes, [name]: '…' };
		try {
			probes = { ...probes, [name]: probeLabel(await api.probeRoute(name)) };
		} catch (e) {
			probes = { ...probes, [name]: describe(e) };
		}
	}

	async function copyConfig() {
		if (created) copied = await copyText(created.config);
	}

	/** izmjene ruta, L4, peerova, provjera i nadogradnja Caddyja traže `cluster.settings`; „prikaži kao“ samo čita */
	const manage = $derived(canCluster(session.me, 'cluster.settings'));
	const locked = $derived(!manage || viewingAs(session.me));
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('rute.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('rute.naslov')}</h1>
	</div>
	{#if ov}
		<div class="meta">{t('rute.meta', { r: ov.routes.length, p: ov.peers.length })}</div>
	{/if}
</div>

<p class="mu intro">{t('rute.opis')}</p>

{#if message}<div class="note info msg" role="status">{message}</div>{/if}
{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}

{#if created}
	<Panel legend={t('rute.konfiguracija', { ime: created.name })}>
		<div class="note once" role="status">{t('rute.jednom')}</div>
		<pre class="conf" data-testid="wg-config">{created.config}</pre>
		<div class="btns">
			<Btn variant="dark" onclick={() => created && download(created.config, `${created.name}-wg0.conf`)}
				>{t('rute.preuzmi')}</Btn
			>
			<Btn onclick={copyConfig}>{t('rute.kopiraj')}</Btn>
			<Btn onclick={() => (created = null)}>{t('rute.zatvori')}</Btn>
			{#if copied}<span class="mu">{t('rute.kopirano')}</span>{/if}
		</div>
	</Panel>
{/if}

{#if ov}
	<div class="stack">
		<Panel legend={t('rute.rute')}>
			{#if httpRoutes.length === 0}
				<p class="empty">{t('rute.praznoRute')}</p>
			{:else}
				<table class="tight">
					<thead>
						<tr>
							<th class="w-led"></th>
							<th>{t('rute.ime')}</th>
							<th>{t('rute.domena')}</th>
							<th>{t('rute.upstream')}</th>
							<th>{t('rute.nacin')}</th>
							<th>{t('rute.basicAuth')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each httpRoutes as r (r.name)}
							<tr>
								<td><Led state={r.excluded ? 'err' : 'ok'} title={r.excluded ?? undefined} /></td>
								<td><b>{r.name}</b></td>
								<td>{r.domain}</td>
								<td>
									<code>{r.upstream}</code>
									{#if r.resolved}<span class="mu">{t('rute.zakucano', { adresa: r.resolved })}</span>{/if}
									{#if r.tlsSkipVerify}<Chip variant="drift">{t('rute.tlsSkip')}</Chip>{/if}
									{#if r.excluded}<div class="err">{t('rute.izostavljena', { razlog: r.excluded })}</div>{/if}
									{#if probes[r.name]}<div class="mu">{probes[r.name]}</div>{/if}
								</td>
								<td>{r.via === 'wg' ? `${t('rute.krozWg')} (${r.peer})` : t('rute.izravno')}</td>
								<td>{r.basicAuthUser ?? '–'}</td>
								<td class="acts">
									{#if manage}
									<button type="button" class="link" disabled={locked} onclick={() => probe(r.name)}>{t('rute.provjeri')}</button>
									<button type="button" class="link" disabled={locked} onclick={() => editRoute(r)}>{t('rute.uredi')}</button>
									<button
										type="button"
										class="link"
										disabled={locked}
										onclick={() => (confirm = { kind: 'route', name: r.name, domain: r.domain ?? undefined })}
										>{t('rute.obrisi')}</button
									>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			{#if manage}<div class="btns"><Btn variant="dark" disabled={busy || locked} onclick={newRoute}>{t('rute.novaRuta')}</Btn></div>{/if}
		</Panel>

		{#if routeForm}
			<Panel legend={routeForm.editing ? routeForm.name : t('rute.novaRuta')}>
				<form
					onsubmit={(e) => {
						e.preventDefault();
						saveRoute();
					}}
				>
					{#if !routeForm.editing}
						<div class="field">
							<label for="r-name">{t('rute.ime')}</label>
							<input id="r-name" type="text" bind:value={routeForm.name} autocomplete="off" />
						</div>
					{/if}
					<div class="field">
						<label for="r-domain">{t('rute.domena')}</label>
						<input id="r-domain" type="text" bind:value={routeForm.domain} autocomplete="off" />
					</div>
					<div class="field">
						<label for="r-upstream">{t('rute.upstream')}<small>{t('rute.upstreamPomoc')}</small></label>
						<input id="r-upstream" type="text" bind:value={routeForm.upstream} autocomplete="off" />
					</div>
					<div class="field">
						<span class="lbl">{t('rute.nacin')}</span>
						<div class="radio">
							<label><input type="radio" bind:group={routeForm.via} value="direct" />{t('rute.izravno')}</label>
							<label><input type="radio" bind:group={routeForm.via} value="wg" />{t('rute.krozWg')}</label>
						</div>
					</div>
					{#if routeForm.via === 'wg'}
						<div class="field">
							<label for="r-peer">{t('rute.peer')}</label>
							<select id="r-peer" bind:value={routeForm.peer}>
								<option value="">{t('rute.odaberiPeer')}</option>
								{#each ov.peers as p (p.name)}
									<option value={p.name}>{p.name} ({[p.ip, ...p.subnets].join(', ')})</option>
								{/each}
							</select>
						</div>
					{:else}
						<div class="field">
							<span class="lbl"></span>
							<div>
								<label class="check"
									><input type="checkbox" bind:checked={routeForm.allowPrivate} />{t('rute.privatno')}</label
								>
								<small class="mu">{t('rute.privatnoPomoc')}</small>
							</div>
						</div>
					{/if}
					{#if https}
						<div class="field">
							<span class="lbl"></span>
							<div>
								<label class="check"
									><input type="checkbox" bind:checked={routeForm.tlsSkipVerify} />{t('rute.tlsSkip')}</label
								>
								{#if routeForm.tlsSkipVerify}
									<div class="note bad warn" role="alert">{t('rute.tlsSkipUpozorenje')}</div>
								{/if}
							</div>
						</div>
					{/if}
					<div class="field">
						<label for="r-headers">{t('rute.zaglavlja')}<small>{t('rute.zaglavljaPomoc')}</small></label>
						<textarea id="r-headers" rows="3" bind:value={routeForm.headers}></textarea>
					</div>
					<div class="field">
						<span class="lbl">{t('rute.basicAuth')}</span>
						<label class="check"
							><input type="checkbox" bind:checked={routeForm.auth} />{t('rute.basicAuthUkljuci')}</label
						>
					</div>
					{#if routeForm.auth}
						<div class="field">
							<label for="r-user">{t('rute.korisnik')}</label>
							<input id="r-user" type="text" bind:value={routeForm.authUser} autocomplete="off" />
						</div>
						<div class="field">
							<label for="r-pass">{t('rute.lozinka')}<small>{t('rute.lozinkaPomoc')}</small></label>
							<input id="r-pass" type="password" bind:value={routeForm.authPassword} autocomplete="new-password" />
						</div>
					{/if}
					{#if routeForm.snippet}
						<div class="field">
							<span class="lbl">{t('rute.caddy')}</span>
							<pre class="snip">{routeForm.snippet}</pre>
						</div>
					{/if}
					<div class="btns">
						<Btn variant="primary" type="submit" disabled={busy}>{t('rute.spremiRutu')}</Btn>
						<Btn onclick={() => (routeForm = null)}>{t('rute.odustani')}</Btn>
					</div>
				</form>
			</Panel>
		{/if}

		<Panel legend={t('l4.naslov')} sub={t('l4.opis')}>
			{#if external}
				<div class="note info msg" role="note">{t('caddy.vlastitiL4')}</div>
			{:else if imageNoL4 && ov.caddyImage}
				<div class="note bad msg" role="alert" data-testid="caddy-outdated">
					{t('l4.staraSlika', { trenutna: ov.caddyImage.current ?? '?', nova: ov.caddyImage.wanted })}
					<div class="btns">
						{#if manage}
							<Btn variant="dark" disabled={busy || locked} onclick={() => (confirmUpgrade = true)}>{t('l4.nadogradi')}</Btn>
						{/if}
					</div>
				</div>
			{:else if imageOther && ov.caddyImage}
				<div class="note info msg" data-testid="caddy-other-image">
					{t('l4.drugaSlika', { trenutna: ov.caddyImage.current ?? '?', nova: ov.caddyImage.wanted })}
				</div>
			{/if}
			{#if l4Excluded.length > 0}
				<div class="note bad msg" data-testid="l4-excluded">
					<b>{t('l4.izostavljeniServisi')}</b>
					<ul>
						{#each l4Excluded as [svc, why] (svc)}
							<li>
								<a href={`/services/${encodeURIComponent(svc)}`}>{svc}</a>: {why}
							</li>
						{/each}
					</ul>
				</div>
			{/if}
			{#if ov.edgeFirewallPolicy === 'deferred'}
				<div class="note msg" data-testid="l4-firewall-deferred">{t('l4.vatrozidOdgoden', { edge: ov.edgeNode ?? '' })}</div>
			{/if}
			{#if !external}<div class="note info msg">{t('l4.prekidUpozorenje')}</div>{/if}
			{#if l4Routes.length === 0 && serviceL4.length === 0}
				<p class="empty">{t('l4.prazno')}</p>
			{:else}
				<table class="tight">
					<thead>
						<tr>
							<th class="w-led"></th>
							<th>{t('rute.ime')}</th>
							<th>{t('l4.port')}</th>
							<th>{t('l4.tls')}</th>
							<th>{t('rute.upstream')}</th>
							<th>{t('rute.nacin')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each l4Routes as r (r.name)}
							<tr>
								<td><Led state={r.excluded ? 'err' : 'ok'} title={r.excluded ?? undefined} /></td>
								<td><b>{r.name}</b></td>
								<td><code>{r.listen}/{r.kind}</code></td>
								<td>{t(`l4.tls_${r.tls ?? 'none'}`)}{#if r.sni}<div class="mu">{r.sni}</div>{/if}</td>
								<td>
									<code>{r.upstream}</code>
									{#if r.resolved}<span class="mu">{t('rute.zakucano', { adresa: r.resolved })}</span>{/if}
									{#if r.excluded}<div class="err">{t('rute.izostavljena', { razlog: r.excluded })}</div>{/if}
									{#if probes[r.name]}<div class="mu">{probes[r.name]}</div>{/if}
								</td>
								<td>{r.via === 'wg' ? `${t('rute.krozWg')} (${r.peer})` : t('rute.izravno')}</td>
								<td class="acts">
									{#if manage}
									<button type="button" class="link" disabled={locked} onclick={() => probe(r.name)}>{t('rute.provjeri')}</button>
									<button type="button" class="link" disabled={locked} onclick={() => editL4(r)}>{t('rute.uredi')}</button>
									<button
										type="button"
										class="link"
										disabled={locked}
										onclick={() =>
											(confirm = { kind: 'route', name: r.name, domain: `${r.listen}/${r.kind}` })}
										>{t('rute.obrisi')}</button
									>
									{/if}
								</td>
							</tr>
						{/each}
						{#each serviceL4 as l (l.owner)}
							<tr>
								<td><Led state="ok" /></td>
								<td>
									<a href={`/services/${encodeURIComponent(l.owner.split('/')[0])}`}
										>{t('l4.servis', { ime: l.owner.split('/')[0] })}</a
									>
								</td>
								<td><code>{l.key}</code></td>
								<td>{t(`l4.tls_${l.tls}`)}{#if l.sni}<div class="mu">{l.sni}</div>{/if}</td>
								<td class="mu" colspan="3">{t('l4.uPostavkama')}</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			{#if manage && !external}<div class="btns"><Btn variant="dark" disabled={busy || locked} onclick={newL4}>{t('l4.nova')}</Btn></div>{/if}
		</Panel>

		{#if l4Form}
			<Panel legend={l4Form.editing ? l4Form.name : t('l4.nova')}>
				<form
					onsubmit={(e) => {
						e.preventDefault();
						onSaveL4();
					}}
				>
					{#if !l4Form.editing}
						<div class="field">
							<label for="l4-name">{t('rute.ime')}</label>
							<input id="l4-name" type="text" bind:value={l4Form.name} autocomplete="off" />
						</div>
					{/if}
					<div class="field">
						<span class="lbl">{t('l4.protokol')}</span>
						<div class="radio">
							<label><input type="radio" bind:group={l4Form.protocol} value="tcp" />TCP</label>
							<label><input type="radio" bind:group={l4Form.protocol} value="udp" />UDP</label>
						</div>
					</div>
					<div class="field">
						<label for="l4-listen">{t('l4.port')}<small>{t('l4.portPomoc')}</small></label>
						<input id="l4-listen" type="text" inputmode="numeric" bind:value={l4Form.listen} autocomplete="off" />
					</div>
					<div class="field">
						<label for="l4-upstream">{t('rute.upstream')}<small>{t('l4.upstreamPomoc')}</small></label>
						<input id="l4-upstream" type="text" bind:value={l4Form.upstream} autocomplete="off" />
					</div>
					{#if l4Form.protocol === 'tcp'}
						<div class="field">
							<label for="l4-tls">{t('l4.tls')}</label>
							<select id="l4-tls" bind:value={l4Form.tls}>
								<option value="none">{t('l4.tls_none')}</option>
								<option value="terminate">{t('l4.tls_terminate')}</option>
								<option value="passthrough">{t('l4.tls_passthrough')}</option>
							</select>
						</div>
						{#if l4Form.tls !== 'none'}
							<div class="field">
								<label for="l4-sni">{t('l4.sni')}<small>{t(`l4.sniPomoc_${l4Form.tls}`)}</small></label>
								<input id="l4-sni" type="text" bind:value={l4Form.sni} autocomplete="off" />
							</div>
						{/if}
					{/if}
					<div class="field">
						<span class="lbl">{t('rute.nacin')}</span>
						<div class="radio">
							<label><input type="radio" bind:group={l4Form.via} value="direct" />{t('rute.izravno')}</label>
							<label><input type="radio" bind:group={l4Form.via} value="wg" />{t('rute.krozWg')}</label>
						</div>
					</div>
					{#if l4Form.via === 'wg'}
						<div class="field">
							<label for="l4-peer">{t('rute.peer')}</label>
							<select id="l4-peer" bind:value={l4Form.peer}>
								<option value="">{t('rute.odaberiPeer')}</option>
								{#each ov.peers as p (p.name)}
									<option value={p.name}>{p.name} ({[p.ip, ...p.subnets].join(', ')})</option>
								{/each}
							</select>
						</div>
					{:else}
						<div class="field">
							<span class="lbl"></span>
							<div>
								<label class="check"
									><input type="checkbox" bind:checked={l4Form.allowPrivate} />{t('rute.privatno')}</label
								>
								<small class="mu">{t('rute.privatnoPomoc')}</small>
							</div>
						</div>
					{/if}
					{#if l4Err && String(l4Form.listen).trim() !== ''}
						<div class="note bad warn" role="alert">{t(l4Err)}</div>
					{/if}
					{#if l4Form.snippet}
						<div class="field">
							<span class="lbl">{t('rute.caddy')}</span>
							<pre class="snip">{l4Form.snippet}</pre>
						</div>
					{/if}
					<div class="btns">
						<Btn variant="primary" type="submit" disabled={busy || l4Err !== null}>{t('rute.spremiRutu')}</Btn>
						<Btn onclick={() => (l4Form = null)}>{t('rute.odustani')}</Btn>
					</div>
				</form>
			</Panel>
		{/if}

		<Panel legend={t('rute.peerovi')} sub={t('rute.peeroviOpis')}>
			{#if ov.handshakeError}
				<div class="note msg">{t('rute.handshakeGreska', { poruka: ov.handshakeError })}</div>
			{/if}
			{#if ov.peers.length === 0}
				<p class="empty">{t('rute.praznoPeerovi')}</p>
			{:else}
				<table class="tight">
					<thead>
						<tr>
							<th class="w-led"></th>
							<th>{t('rute.ime')}</th>
							<th>{t('rute.adresa')}</th>
							<th>{t('rute.podmreze')}</th>
							<th>{t('rute.handshake')}</th>
							<th>{t('rute.koriste')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each ov.peers as p (p.name)}
							<tr>
								<td
									><Led
										state={p.handshakeAge === null ? 'off' : p.handshakeAge <= 180 ? 'ok' : 'warn'}
										title={handshakeLabel(p.handshakeAge)}
									/></td
								>
								<td><b>{p.name}</b></td>
								<td><code>{p.ip}</code></td>
								<td>{p.subnets.length ? p.subnets.join(', ') : '–'}</td>
								<td>{handshakeLabel(p.handshakeAge)}</td>
								<td>{p.usedBy.length ? p.usedBy.join(', ') : '–'}</td>
								<td class="acts">
									{#if manage}
									<button type="button" class="link" disabled={locked} onclick={() => editPeer(p)}>{t('rute.uredi')}</button>
									<button
										type="button"
										class="link"
										disabled={locked}
										onclick={() => (confirm = { kind: 'peer', name: p.name })}>{t('rute.obrisi')}</button
									>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			{#if manage}<div class="btns"><Btn variant="dark" disabled={busy || locked} onclick={newPeer}>{t('rute.noviPeer')}</Btn></div>{/if}
		</Panel>

		{#if peerForm}
			<Panel legend={peerForm.editing ? peerForm.name : t('rute.noviPeer')}>
				<form
					onsubmit={(e) => {
						e.preventDefault();
						savePeer();
					}}
				>
					{#if !peerForm.editing}
						<div class="field">
							<label for="p-name">{t('rute.imePeera')}</label>
							<input id="p-name" type="text" bind:value={peerForm.name} autocomplete="off" />
						</div>
					{/if}
					<div class="field">
						<span class="lbl">{t('rute.kljuc')}</span>
						<div>
							<div class="radio">
								{#if peerForm.editing}
									<label><input type="radio" bind:group={peerForm.key} value="keep" />{t('rute.kljucZadrzi')}</label>
								{/if}
								<label class:dis={!keySupport}
									><input type="radio" bind:group={peerForm.key} value="generate" disabled={!keySupport} />{t(
										'rute.kljucGeneriraj'
									)}</label
								>
								<label><input type="radio" bind:group={peerForm.key} value="paste" />{t('rute.kljucZalijepi')}</label>
							</div>
							{#if !keySupport}<small class="mu">{t('rute.kljucNepodrzan')}</small>{/if}
						</div>
					</div>
					{#if peerForm.key === 'paste'}
						<div class="field">
							<label for="p-key">{t('rute.javniKljuc')}</label>
							<input id="p-key" type="text" bind:value={peerForm.publicKey} autocomplete="off" />
						</div>
					{/if}
					<div class="field">
						<label for="p-subnets">{t('rute.podmreze')}<small>{t('rute.podmrezePomoc')}</small></label>
						<textarea id="p-subnets" rows="2" bind:value={peerForm.subnets}></textarea>
					</div>
					<div class="field">
						<span class="lbl"></span>
						<div>
							<label class="check"
								><input type="checkbox" bind:checked={peerForm.allowPublic} />{t('rute.javnePodmreze')}</label
							>
							{#if peerForm.allowPublic}
								<div class="note bad warn" role="alert">{t('rute.javnePodmrezeUpozorenje')}</div>
							{/if}
						</div>
					</div>
					<div class="field">
						<label for="p-endpoint">{t('rute.endpoint')}<small>{t('rute.endpointPomoc')}</small></label>
						<input id="p-endpoint" type="text" bind:value={peerForm.endpoint} autocomplete="off" />
					</div>
					<div class="field">
						<label for="p-keepalive">{t('rute.keepalive')}</label>
						<!-- tekst, ne number: preglednik bi „abc“ tiho pretvorio u prazno; provjera je u keepaliveValue -->
						<input id="p-keepalive" type="text" inputmode="numeric" bind:value={peerForm.keepalive} />
					</div>
					<div class="btns">
						<Btn variant="primary" type="submit" disabled={busy}>{t('rute.spremiPeer')}</Btn>
						<Btn onclick={() => (peerForm = null)}>{t('rute.odustani')}</Btn>
					</div>
				</form>
			</Panel>
		{/if}
	</div>
{/if}

<Confirm
	open={confirm !== null && confirmPorts === null}
	message={confirm?.kind === 'route'
		? t('rute.brisanjeRute', { ime: confirm.name, domena: confirm.domain ?? '' })
		: t('rute.brisanjePeera', { ime: confirm?.name ?? '' })}
	confirmLabel={t('rute.obrisiDa')}
	onconfirm={confirmRemove}
	oncancel={() => (confirm = null)}
/>

<Confirm
	open={confirmPorts !== null}
	message={confirmPorts?.message ?? ''}
	confirmLabel={t('l4.potvrdaDa')}
	onconfirm={() => confirmPorts?.run()}
	oncancel={() => {
		confirmPorts = null;
		confirm = null;
	}}
/>

<Confirm
	open={confirmUpgrade}
	message={t('l4.nadogradnjaPotvrda', { nova: ov?.caddyImage?.wanted ?? '' })}
	confirmLabel={t('l4.nadogradi')}
	onconfirm={upgradeCaddy}
	oncancel={() => (confirmUpgrade = false)}
/>

<style>
	.intro {
		margin: -10px 0 18px;
		max-width: 80ch;
	}

	.msg {
		margin-bottom: 14px;
	}

	.acts {
		white-space: nowrap;
		text-align: end;
	}

	.acts .link + .link {
		margin-inline-start: 12px;
	}

	.lbl {
		font-weight: 500;
	}

	.conf,
	.snip {
		font: 12px/1.6 var(--mono);
		white-space: pre-wrap;
		word-break: break-all;
		background: var(--scr);
		color: var(--scrtx);
		padding: 10px 12px;
		margin: 10px 0;
	}

	.once,
	.warn {
		margin-top: 8px;
	}

	.radio label.dis {
		opacity: 0.4;
	}

	.check + small {
		display: block;
		margin-top: 4px;
	}

	.btns {
		margin-top: 14px;
	}
</style>
