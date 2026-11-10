<script lang="ts">
	import { api, describe, type PeerView, type RouteView, type RoutesOverview } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { copyText } from '#lib/nodes/nodes.ts';
	import {
		createPeer,
		download,
		handshakeLabel,
		headersText,
		InputError,
		keepaliveValue,
		keyGenSupported,
		parseHeaders,
		parseSubnets,
		probeLabel
	} from '#lib/routes.ts';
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
	}

	let routeForm = $state<RouteForm | null>(null);
	let peerForm = $state<PeerForm | null>(null);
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
		routeForm = {
			editing: true,
			name: r.name,
			domain: r.domain,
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

	function newPeer() {
		routeForm = null;
		peerForm = {
			editing: false,
			name: '',
			key: keySupport ? 'generate' : 'paste',
			publicKey: '',
			existingKey: '',
			subnets: '',
			endpoint: '',
			keepalive: 25,
			allowPublic: false
		};
	}

	function editPeer(p: PeerView) {
		routeForm = null;
		peerForm = {
			editing: true,
			name: p.name,
			key: 'keep',
			publicKey: '',
			existingKey: p.publicKey,
			subnets: p.subnets.join('\n'),
			endpoint: p.endpoint ?? '',
			keepalive: p.keepalive,
			allowPublic: p.allowPublic ?? false
		};
	}

	function start() {
		busy = true;
		error = null;
		message = null;
	}

	function outcome(r: { commit: string; applied?: boolean; applyError: string | null }, ok: string) {
		message = r.applyError
			? t('rute.nijePrimijenjeno', { commit: short(r.commit), greska: r.applyError })
			: t(ok, { commit: short(r.commit) });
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
			error = describe(e);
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
				const r = await createPeer(
					f.name.trim(),
					input,
					ov?.head ?? null,
					f.key === 'paste' ? f.publicKey : undefined
				);
				created = { name: r.saved.peer.name, config: r.config };
				copied = false;
				outcome(r.saved, 'rute.spremljeno');
			}
			peerForm = null;
			await load();
		} catch (e) {
			error = e instanceof InputError ? e.message : describe(e);
		} finally {
			busy = false;
		}
	}

	async function remove() {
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
			error = describe(e);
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
			{#if ov.routes.length === 0}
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
						{#each ov.routes as r (r.name)}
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
									<button type="button" class="link" onclick={() => probe(r.name)}>{t('rute.provjeri')}</button>
									<button type="button" class="link" onclick={() => editRoute(r)}>{t('rute.uredi')}</button>
									<button
										type="button"
										class="link"
										onclick={() => (confirm = { kind: 'route', name: r.name, domain: r.domain })}
										>{t('rute.obrisi')}</button
									>
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			<div class="btns"><Btn variant="dark" disabled={busy} onclick={newRoute}>{t('rute.novaRuta')}</Btn></div>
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
									<button type="button" class="link" onclick={() => editPeer(p)}>{t('rute.uredi')}</button>
									<button type="button" class="link" onclick={() => (confirm = { kind: 'peer', name: p.name })}
										>{t('rute.obrisi')}</button
									>
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			<div class="btns"><Btn variant="dark" disabled={busy} onclick={newPeer}>{t('rute.noviPeer')}</Btn></div>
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
	open={confirm !== null}
	message={confirm?.kind === 'route'
		? t('rute.brisanjeRute', { ime: confirm.name, domena: confirm.domain ?? '' })
		: t('rute.brisanjePeera', { ime: confirm?.name ?? '' })}
	confirmLabel={t('rute.obrisiDa')}
	onconfirm={remove}
	oncancel={() => (confirm = null)}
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
		text-align: right;
	}

	.acts .link + .link {
		margin-left: 12px;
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
