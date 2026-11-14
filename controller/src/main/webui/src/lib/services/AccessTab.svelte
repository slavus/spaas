<script lang="ts">
	import { displayRoleName } from '../settings/rbac';
	import { can, scopeText, viewingAs } from '../access';
	import { api, describe, type AccessOptions, type AccessRow } from '../api';
	import { t } from '../i18n/t';
	import { refreshMe, session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import Deny from '../ui/Deny.svelte';
	import { accessKind, sortedRows } from './access';

	/**
	 * Kartica Pristup (mockup `svcAccess`): tko ima pristup servisu iz sva tri izvora, dodjela uloge na servis i
	 * uklanjanje izravne dodjele. Dodjele su u `cluster/rbac.yml` (svaka izmjena je commit); kontroler provjerava
	 * `svc.access` i da uloga nema pravo koje dodjeljivač nema.
	 */
	interface Props {
		service: string;
		/** tim servisa (`labels.tim`) za napomenu o izvorima */
		team?: string | null;
	}

	let { service, team = null }: Props = $props();

	let rows = $state<AccessRow[] | null>(null);
	let loadError = $state<unknown>(null);
	let options = $state<AccessOptions | null>(null);
	let user = $state('');
	let role = $state('');
	let busy = $state(false);
	let error = $state<unknown>(null);
	let done = $state<string | null>(null);
	/** uklanjanje vlastite dodjele traži potvrdu (korisnik time može izgubiti pristup servisu) */
	let confirmSelf = $state<AccessRow | null>(null);
	/** „ukloni“ samo za uloge koje dodjeljivač smije dati (kontroler inače odbija s GRANT_EXCEEDS_OWN) */
	const removable = $derived(new Set((options?.roles ?? []).map((r) => r.id)));

	const manage = $derived(can(session.me, 'svc.access', service));
	const locked = $derived(!manage || viewingAs(session.me));

	$effect(() => {
		const n = service;
		void load(n);
		if (manage) void loadOptions(n);
	});

	async function load(n: string) {
		try {
			rows = sortedRows(await api.serviceAccess(n));
			loadError = null;
		} catch (e) {
			loadError = e;
		}
	}

	async function loadOptions(n: string) {
		try {
			options = await api.accessOptions(n);
			if (!user) user = options.users[0]?.username ?? '';
			if (!role) role = options.roles[0]?.id ?? '';
		} catch {
			options = null;
		}
	}

	async function run(action: () => Promise<unknown>, message: string) {
		busy = true;
		error = null;
		done = null;
		try {
			await action();
			done = message;
			await load(service);
			// vlastita dodjela (ili dodjela drugome koja mijenja ponudu) mijenja i moja prava
			void refreshMe();
			if (manage) void loadOptions(service);
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	const grant = () =>
		run(() => api.grantAccess(service, user, role), t('pristup.dodijeljenoKorisniku', { korisnik: user }));

	const revokeNow = (r: AccessRow) =>
		run(() => api.revokeAccess(service, r.user, r.role), t('pristup.uklonjeno', { korisnik: r.user }));

	function revoke(r: AccessRow) {
		if (r.user === session.me?.username) confirmSelf = r;
		else void revokeNow(r);
	}

	function sourceText(r: AccessRow): string {
		return r.source === 'ldap'
			? t('pristup.izvorLdap')
			: r.source === 'local'
				? t('pristup.izvorLokalni')
				: t('pristup.izvorNepoznat');
	}

	function originLabel(r: AccessRow): string {
		if (r.origin === 'izravno') return t('pristup.izravno');
		if (r.origin.startsWith('LDAP ')) return r.origin.slice('LDAP '.length);
		if (r.origin === 'app.yml') return t('pristup.porijekloAppYml');
		return t('pristup.porijekloUgradeno');
	}
</script>

<div class="gm">
	<div>
		{#if loadError}
			<div class="note bad" role="alert">{describe(loadError)}</div>
		{:else if rows === null}
			<p class="mu">{t('pristup.ucitavam')}</p>
		{:else if rows.length === 0}
			<p class="empty">{t('pristup.prazno')}</p>
		{:else}
			<table class="tight">
				<thead>
					<tr>
						<th>{t('pristup.korisnik')}</th>
						<th>{t('pristup.izvor')}</th>
						<th>{t('pristup.uloga')}</th>
						<th>{t('pristup.opseg')}</th>
						<th>{t('pristup.dodijeljeno')}</th>
						<th></th>
					</tr>
				</thead>
				<tbody>
					{#each rows as r (`${r.user}|${r.role}|${r.scope}|${r.origin}`)}
						{@const kind = accessKind(r, service)}
						<tr>
							<td><b>{r.user}</b></td>
							<td class="mu">{sourceText(r)}</td>
							<td>{displayRoleName(r.role, r.roleName)}</td>
							<td class="mu">{scopeText(r.scope)}</td>
							<td class="mu">{originLabel(r)}</td>
							<td class="act">
								{#if kind === 'direct' && manage && removable.has(r.role)}
									<button
										type="button"
										class="u"
										disabled={locked || busy}
										aria-label={t('pristup.ukloniZa', { korisnik: r.user, uloga: displayRoleName(r.role, r.roleName) })}
										onclick={() => revoke(r)}>{t('pristup.ukloni')}</button
									>
								{:else if kind === 'ldap'}
									<Chip variant="ghost">{t('pristup.izLdapa')}</Chip>
								{:else if kind === 'appYml'}
									<Chip variant="ghost">{t('pristup.izAppYml')}</Chip>
								{:else if kind === 'builtin'}
									<Chip variant="ghost">{t('pristup.ugradeno')}</Chip>
								{/if}
							</td>
						</tr>
					{/each}
				</tbody>
			</table>
		{/if}

		{#if manage}
			<div class="btns grant">
				<select aria-label={t('pristup.korisnik')} bind:value={user} disabled={locked || busy}>
					{#each options?.users ?? [] as u (u.username)}
						<option value={u.username}
							>{u.source === 'ldap' ? t('pristup.korisnikLdap', { ime: u.username }) : u.username}</option
						>
					{/each}
				</select>
				<select aria-label={t('pristup.uloga')} bind:value={role} disabled={locked || busy}>
					{#each options?.roles ?? [] as r (r.id)}
						<option value={r.id}>{displayRoleName(r.id, r.name)}</option>
					{/each}
				</select>
				<Btn variant="dark" disabled={locked || busy || !user || !role} onclick={grant}>{t('pristup.dodijeli')}</Btn>
			</div>
			{#if error}<div class="note bad" role="alert">{describe(error)}</div>{/if}
			{#if done}<p class="mu" role="status">{done}</p>{/if}
		{:else}
			<Deny perm="svc.access" />
		{/if}
	</div>
	<div class="note info">{t('pristup.napomena', { tim: team ?? t('pristup.bezTima') })}</div>
</div>

<Confirm
	open={confirmSelf !== null}
	message={t('pristup.potvrdaSebe', { uloga: confirmSelf ? displayRoleName(confirmSelf.role, confirmSelf.roleName) : '' })}
	confirmLabel={t('pristup.ukloni')}
	onconfirm={() => {
		const r = confirmSelf;
		confirmSelf = null;
		if (r) void revokeNow(r);
	}}
	oncancel={() => (confirmSelf = null)}
/>

<style>
	.act {
		text-align: end;
		white-space: nowrap;
	}

	.act .u {
		background: none;
		border: 0;
		padding: 0;
		font: inherit;
		font-size: 12.5px;
		text-decoration: underline;
		cursor: pointer;
		color: inherit;
	}

	.grant {
		margin-top: 16px;
		display: flex;
		gap: 10px;
		flex-wrap: wrap;
		align-items: center;
	}

	.grant select {
		width: auto;
		min-width: 160px;
	}

	.gm > .note {
		align-self: start;
	}
</style>
