<script lang="ts">
	import { ConflictError, api, describe, type LdapGroupMapping, type LdapSettings, type LdapView, type RoleView } from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { CLUSTER_ONLY_ROLES, grantText, loadServiceFacts, roleName, scopeOptions, scopeText, teamsFrom, type ServiceFacts } from '#lib/settings/rbac.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Postavke → LDAP (mockup `setLdap`): postavke iz `rbac.yml`, LDAP servis u klasteru (servis s `internal: true`) ili
	 * vanjski URL, test veze i korisnika te mapiranje grupa na uloge. Bind lozinka se samo upisuje: kontroler je nikad ne
	 * vraća, polje se ne popunjava i prazni se nakon spremanja. Promjena adrese, servisa, CA ili StartTLS-a traži ponovni
	 * upis lozinke (422 BIND_PASSWORD_REQUIRED).
	 */
	let view = $state<LdapView | null>(null);
	let form = $state<LdapSettings | null>(null);
	let mode = $state<'service' | 'url'>('url');
	let serviceName = $state('');
	let password = $state('');
	let roles = $state<RoleView[]>([]);
	let facts = $state<ServiceFacts>({ names: [], specs: [] });
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	let testLines = $state<string[] | null>(null);
	let testUser = $state('');

	let mapGroup = $state('');
	let mapRole = $state('viewer');
	let mapScope = $state('cluster');
	/** `admin` i `operator` samo na cijelom klasteru (kontroler drugačije odbija s 422) */
	const mapRoles = $derived(
		mapScope === 'cluster' ? roles : roles.filter((r) => !CLUSTER_ONLY_ROLES.includes(r.id))
	);
	$effect(() => {
		if (mapRoles.length && !mapRoles.some((r) => r.id === mapRole)) mapRole = mapRoles[0].id;
	});
	/** potvrda spremanja koje gasi LDAP ili mijenja adresu (odjava LDAP korisnika, prijelaz mreže LDAP servisa) */
	let confirmSave = $state<string | null>(null);

	/** servisi koje kontroler prihvaća kao LDAP klastera: `internal: true` i izloženi kontejner */
	const internal = $derived(facts.specs.filter((s) => s.internal && s.expose));
	const scopes = $derived(
		scopeOptions(
			facts.names,
			teamsFrom(
				facts.specs,
				(form?.groups ?? []).map((g) => g.scope)
			)
		)
	);

	$effect(() => {
		load();
		api.roles().then(
			(r) => (roles = r.roles),
			() => (roles = [])
		);
		loadServiceFacts(true).then(
			(f) => (facts = f),
			() => undefined
		);
	});

	async function load() {
		try {
			const v = await api.ldap();
			view = v;
			form = { ...v.settings, groups: v.settings.groups.map((g) => ({ ...g })) };
			mode = v.settings.service ? 'service' : 'url';
			serviceName = v.settings.service?.service ?? '';
		} catch (e) {
			error = describe(e);
		}
	}

	/** postavke za slanje: samo izabrani način spajanja (servis ili URL s TLS postavkama) */
	function settings(): LdapSettings {
		const f = form!;
		const spec = internal.find((s) => s.name === serviceName);
		const service =
			mode === 'service'
				? spec?.expose
					? { service: spec.name, container: spec.expose.container, port: spec.expose.port }
					: view?.settings.service?.service === serviceName
						? view.settings.service
						: null
				: null;
		return {
			...f,
			url: mode === 'url' ? f.url : null,
			startTls: mode === 'url' ? f.startTls : false,
			caCertPem: mode === 'url' ? f.caCertPem : null,
			service,
			groups: f.groups.map((g) => ({ ...g }))
		};
	}

	/**
	 * Spremanje koje isključuje uključen LDAP ili mijenja adresu poslužitelja traži potvrdu: isključenje odjavljuje
	 * sve LDAP korisnike, a promjena LDAP servisa mijenja mrežu spaas-ldap (kratak restart LDAP servisa).
	 */
	function requestSave() {
		if (!form || !view) return;
		const before = view.settings;
		const next = settings();
		if (before.enabled && !next.enabled) {
			confirmSave = t('ldapPostavke.potvrdaIskljuci');
		} else if (
			before.enabled &&
			(next.url !== before.url ||
				JSON.stringify(next.service ?? null) !== JSON.stringify(before.service ?? null))
		) {
			confirmSave = t('ldapPostavke.potvrdaAdresa');
		} else {
			void save();
		}
	}

	async function save() {
		confirmSave = null;
		if (!form || !view) return;
		busy = true;
		error = null;
		message = null;
		try {
			const r = await api.saveLdap(settings(), password === '' ? null : password, view.head);
			message = [t('ldapPostavke.spremljeno', { commit: short(r.commit) }), ...(r.warnings ?? [])].join(' ');
			await load();
		} catch (e) {
			error = e instanceof ConflictError ? t('greska.konflikt') : describe(e);
		} finally {
			// lozinka se nikad ne prikazuje i ne ostaje u stanju stranice
			password = '';
			busy = false;
		}
	}

	async function testConnection() {
		if (!form) return;
		busy = true;
		try {
			testLines = (await api.testLdap(settings(), password === '' ? null : password)).lines;
		} catch (e) {
			testLines = [describe(e)];
		} finally {
			busy = false;
		}
	}

	async function testOneUser() {
		const name = testUser.trim();
		if (!name) return;
		busy = true;
		try {
			const u = await api.testLdapUser(name);
			testLines = [
				u.dn,
				`  ${t('ldapPostavke.grupeRed', { grupe: u.groups.join(', ') || '-' })}`,
				...(u.grants.length
					? u.grants.map((g) => `  → ${grantText(roles, g)}${g.origin === 'izravno' ? ` (${g.origin})` : ''}`)
					: [`  ${t('ldapPostavke.bezUloga')}`])
			];
		} catch (e) {
			testLines = [describe(e)];
		} finally {
			busy = false;
		}
	}

	function addMapping() {
		if (!form || !mapGroup.trim() || !mapRole || !mapScope) return;
		if (mapScope !== 'cluster' && CLUSTER_ONLY_ROLES.includes(mapRole)) return;
		const m: LdapGroupMapping = { group: mapGroup.trim(), role: mapRole, scope: mapScope };
		form.groups = [...form.groups, m];
		mapGroup = '';
	}

	function removeMapping(i: number) {
		if (!form) return;
		form.groups = form.groups.filter((_, j) => j !== i);
	}

	const syncMeta = $derived(
		t('ldapPostavke.zadnjaSinkronizacija', { kad: view?.lastSync ? when(view.lastSync) : t('ldapPostavke.nikad') })
	);
</script>

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}
{#if view?.lastError}
	<div class="note bad msg"><b>{t('ldapPostavke.zadnjaGreska')}</b>{view.lastError}</div>
{/if}

{#if form}
	<div class="gm cols">
		<form
			autocomplete="off"
			onsubmit={(e) => {
				e.preventDefault();
				requestSave();
			}}
		>
			<div class="field">
				<span class="lbl">LDAP</span>
				<label class="check"><input type="checkbox" bind:checked={form.enabled} /> {t('ldapPostavke.ukljucen')}</label>
			</div>
			<div class="field">
				<span class="lbl">{t('ldapPostavke.spajanje')}</span>
				<div class="radio">
					<label><input type="radio" name="ldap-mode" value="service" bind:group={mode} /><span>{t('ldapPostavke.servisKlastera')}</span></label>
					<label><input type="radio" name="ldap-mode" value="url" bind:group={mode} /><span>{t('ldapPostavke.vanjskiUrl')}</span></label>
				</div>
			</div>
			{#if mode === 'service'}
				<div class="field">
					<label for="ldap-svc">{t('ldapPostavke.servis')}<small>{t('ldapPostavke.servisPod')}</small></label>
					<select id="ldap-svc" bind:value={serviceName}>
						<option value="">{t('ldapPostavke.odaberiServis')}</option>
						{#each internal as s (s.name)}
							<option value={s.name}>{s.name} ({s.expose?.container}:{s.expose?.port})</option>
						{/each}
						{#if serviceName && !internal.some((s) => s.name === serviceName)}
							<option value={serviceName}>{serviceName}</option>
						{/if}
					</select>
				</div>
			{:else}
				<div class="field">
					<label for="ldap-url">URL</label>
					<input id="ldap-url" type="text" spellcheck="false" placeholder="ldaps://ldap.example.hr" bind:value={form.url} />
				</div>
				<div class="field">
					<span class="lbl">TLS</span>
					<label class="check"><input type="checkbox" bind:checked={form.startTls} /> {t('ldapPostavke.startTls')}</label>
				</div>
				<div class="field">
					<label for="ldap-ca">{t('ldapPostavke.ca')}<small>{t('ldapPostavke.caPod')}</small></label>
					<textarea id="ldap-ca" class="pem" spellcheck="false" bind:value={form.caCertPem}></textarea>
				</div>
			{/if}
			<div class="field">
				<label for="ldap-binddn">{t('ldapPostavke.bindDn')}</label>
				<input id="ldap-binddn" type="text" spellcheck="false" bind:value={form.bindDn} />
			</div>
			<div class="field">
				<label for="ldap-bindpw">{t('ldapPostavke.bindLozinka')}<small>{t('ldapPostavke.bindLozinkaPod')}</small></label>
				<input
					id="ldap-bindpw"
					type="password"
					aria-label={t('ldapPostavke.bindLozinka')}
					autocomplete="new-password"
					placeholder={view?.hasPassword ? t('ldapPostavke.lozinkaSpremljena') : t('ldapPostavke.lozinkaNema')}
					bind:value={password}
				/>
			</div>
			<div class="field">
				<label for="ldap-base">{t('ldapPostavke.userBase')}</label>
				<input id="ldap-base" type="text" spellcheck="false" bind:value={form.userBase} />
			</div>
			<div class="field">
				<label for="ldap-filter">{t('ldapPostavke.filter')}</label>
				<input id="ldap-filter" type="text" spellcheck="false" bind:value={form.userFilter} />
			</div>
			<div class="field">
				<span class="lbl">{t('ldapPostavke.atributi')}</span>
				<div class="g3">
					<input type="text" spellcheck="false" aria-label={t('ldapPostavke.atrIme')} title={t('ldapPostavke.atrIme')} bind:value={form.uidAttr} />
					<input type="text" spellcheck="false" aria-label={t('ldapPostavke.atrMail')} title={t('ldapPostavke.atrMail')} bind:value={form.mailAttr} />
					<input type="text" spellcheck="false" aria-label={t('ldapPostavke.atrNaziv')} title={t('ldapPostavke.atrNaziv')} bind:value={form.nameAttr} />
				</div>
			</div>
			<div class="field">
				<span class="lbl">{t('ldapPostavke.grupe')}</span>
				<div class="g2b">
					<input type="text" spellcheck="false" aria-label={t('ldapPostavke.groupBase')} title={t('ldapPostavke.groupBase')} bind:value={form.groupBase} />
					<input type="text" spellcheck="false" aria-label={t('ldapPostavke.memberAttr')} title={t('ldapPostavke.memberAttr')} bind:value={form.memberAttr} />
				</div>
			</div>
			<div class="field">
				<label for="ldap-sync">{t('ldapPostavke.sinkronizacija')}</label>
				<select id="ldap-sync" bind:value={form.syncMinutes}>
					<option value={15}>{t('ldapPostavke.svakih15')}</option>
					<option value={60}>{t('ldapPostavke.svakih60')}</option>
					<option value={0}>{t('ldapPostavke.priPrijavi')}</option>
				</select>
			</div>

			<div class="btns acts">
				<Btn variant="dark" disabled={busy} onclick={testConnection}>{t('ldapPostavke.testirajVezu')}</Btn>
				<Btn variant="primary" type="submit" disabled={busy}>{t('ldapPostavke.spremi')}</Btn>
			</div>
			<div class="btns acts">
				<input class="tu" type="text" spellcheck="false" aria-label={t('ldapPostavke.testKorisnik')} placeholder={t('ldapPostavke.testKorisnik')}
					bind:value={testUser}
					onkeydown={(e) => {
						// Enter ovdje testira korisnika, ne sprema postavke
						if (e.key === 'Enter') {
							e.preventDefault();
							testOneUser();
						}
					}}
				/>
				<Btn disabled={busy || !testUser.trim()} onclick={testOneUser}>{t('ldapPostavke.testirajKorisnika')}</Btn>
			</div>
			<p class="mu small">{t('ldapPostavke.testKorisnikaPod')}</p>

			<div class="res">
				<Code title={t('ldapPostavke.rezultat')} meta={syncMeta} text={testLines ? testLines.join('\n') : t('ldapPostavke.pokreniTest')} />
			</div>
		</form>

		<div>
			<h3 class="s">{t('ldapPostavke.mapiranje')}</h3>
			<table class="tight">
				<thead>
					<tr>
						<th>{t('ldapPostavke.grupa')}</th>
						<th>{t('ldapPostavke.mapUloga')}</th>
						<th>{t('ldapPostavke.mapOpseg')}</th>
						<th></th>
					</tr>
				</thead>
				<tbody>
					{#each form.groups as m, i (i)}
						<tr>
							<td class="small">{m.group}</td>
							<td>{roleName(roles, m.role)}</td>
							<td class="mu small">{scopeText(m.scope)}</td>
							<td class="act"><button type="button" class="link" onclick={() => removeMapping(i)}>{t('ldapPostavke.ukloni')}</button></td>
						</tr>
					{:else}
						<tr><td colspan="4" class="mu">{t('ldapPostavke.bezMapiranja')}</td></tr>
					{/each}
				</tbody>
			</table>
			<div class="g3 add">
				<div class="sel">
					<label for="map-group">{t('ldapPostavke.grupa')}</label>
					<input id="map-group" type="text" spellcheck="false" placeholder="cn=grupa,ou=groups,…" bind:value={mapGroup} />
				</div>
				<div class="sel">
					<label for="map-role">{t('ldapPostavke.mapUloga')}</label>
					<select id="map-role" bind:value={mapRole}>
						{#each mapRoles as r (r.id)}<option value={r.id}>{r.name}</option>{/each}
					</select>
				</div>
				<div class="sel">
					<label for="map-scope">{t('ldapPostavke.mapOpseg')}</label>
					<select id="map-scope" bind:value={mapScope}>
						{#each scopes as s (s.value)}<option value={s.value}>{s.label}</option>{/each}
					</select>
				</div>
			</div>
			<div class="btns">
				<button type="button" class="link" disabled={!mapGroup.trim()} onclick={addMapping}>{t('ldapPostavke.dodajMapiranje')}</button>
			</div>
			<p class="mu small">{t('ldapPostavke.mapiranjeSpremi')}</p>

			<div class="note info msg">{t('ldapPostavke.breakglass')}</div>
		</div>
	</div>
{/if}

<Confirm
	open={confirmSave !== null}
	message={confirmSave ?? ''}
	confirmLabel={t('ldapPostavke.spremi')}
	onconfirm={() => void save()}
	oncancel={() => (confirmSave = null)}
/>

<style>
	.cols {
		grid-template-columns: 1fr 420px;
	}

	@media (max-width: 1000px) {
		.cols {
			grid-template-columns: 1fr;
		}
	}

	.lbl {
		font-size: 13px;
	}

	.g3 {
		display: grid;
		grid-template-columns: repeat(3, 1fr);
		gap: 10px;
	}

	.g2b {
		display: grid;
		grid-template-columns: 1fr 1fr;
		gap: 10px;
	}

	.pem {
		font: 12px/1.5 var(--mono);
		min-height: 70px;
		width: 100%;
	}

	.acts {
		margin-top: 16px;
		align-items: center;
	}

	.tu {
		max-width: 220px;
	}

	.res {
		margin-top: 16px;
	}

	.small {
		font-size: 12.5px;
	}

	.add {
		margin-top: 12px;
		gap: 8px;
	}

	.sel {
		display: grid;
		gap: 4px;
		font-size: 12px;
	}

	.act {
		text-align: right;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
		padding: 0;
	}

	.btns {
		margin-top: 10px;
	}

	.msg {
		margin: 12px 0;
	}
</style>
