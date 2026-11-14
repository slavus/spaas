<script lang="ts">
	import { displayRoleName } from './rbac';
	import { api, describe, type RoleView, type UserView } from '../api';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { portal } from '../ui/portal';
	import { focusTrap } from '../ui/focusTrap';
	import { isBreakglass, viewingAs } from '../access';
	import { session } from '../session.svelte.ts';
	import { CLUSTER_ONLY_ROLES, directGrants, grantText, originText } from './rbac';
	import SshKeyDialog from './SshKeyDialog.svelte';

	/**
	 * Korisnik (mockup `userModal`): novi lokalni korisnik ili izmjena postojećeg. Lokalni imaju ime, lozinku (prazno
	 * je bez promjene; nikad se ne prikazuje), onemogućavanje i reset TOTP-a. Izravne dodjele (uloga i opseg) su u
	 * `rbac.yml` i spremaju se jednim commitom; dodjele LDAP korisnika iz grupa uređuju se u kartici LDAP.
	 */
	interface Props {
		/** null: novi lokalni korisnik */
		user: UserView | null;
		roles: RoleView[];
		/** izbor opsega: cijeli klaster, servisi, oznake `tim=` */
		scopes: { value: string; label: string }[];
		/** prijavljeni korisnik (sebe ne briše i ne onemogućuje) */
		self: string;
		onclose: () => void;
		/** spremljeno ili obrisano: poruka za stranicu */
		onsaved: (message: string) => void;
	}

	let { user, roles, scopes, self, onclose, onsaved }: Props = $props();

	const MIN_PASSWORD = 12;

	// svjesno samo početne vrijednosti: obrazac se dalje uređuje lokalno
	// svelte-ignore state_referenced_locally
	const initial = user ? directGrants(user) : [];
	// svelte-ignore state_referenced_locally
	const isNew = user === null;
	/**
	 * Novi korisnik je stvoren (POST uspio), ali nešto nakon toga nije (npr. dodjele): ponovno spremanje više ne
	 * stvara račun (inače 409), nego samo nastavlja s dodjelama.
	 */
	let created = $state(false);
	const creating = $derived(isNew && !created);
	// svelte-ignore state_referenced_locally
	const ldap = user?.source === 'ldap';
	// svelte-ignore state_referenced_locally
	let username = $state(user?.username ?? '');
	// svelte-ignore state_referenced_locally
	let displayName = $state(user?.displayName ?? '');
	let password = $state('');
	// svelte-ignore state_referenced_locally
	let disabled = $state(user?.disabled ?? false);
	let assignments = $state(initial.map((a) => ({ ...a })));
	// svelte-ignore state_referenced_locally
	let newRole = $state(roles.find((r) => r.id !== 'admin')?.id ?? roles[0]?.id ?? '');
	let newScope = $state('cluster');
	/** `admin` i `operator` samo na cijelom klasteru (kontroler drugačije odbija s 422) */
	const roleChoices = $derived(
		newScope === 'cluster' ? roles : roles.filter((r) => !CLUSTER_ONLY_ROLES.includes(r.id))
	);
	$effect(() => {
		if (!roleChoices.some((r) => r.id === newRole)) newRole = roleChoices[0]?.id ?? '';
	});
	let error = $state<string | null>(null);
	let busy = $state(false);
	let confirmDelete = $state(false);
	let confirmTotp = $state(false);
	let sshKeyOpen = $state(false);
	// svelte-ignore state_referenced_locally
	let hasSshKey = $state(user?.hasSshKey ?? false);

	async function closeSshKey() {
		sshKeyOpen = false;
		try {
			hasSshKey = (await api.userSshKey(username)).key !== null;
		} catch {
			// popis korisnika se ionako osvježava nakon spremanja
		}
	}

	const isSelf = $derived(!isNew && user?.username === self);
	const inherited = $derived(user ? user.grants.filter((g) => g.origin !== 'izravno') : []);

	function addAssignment() {
		if (!newRole || !newScope) return;
		if (newScope !== 'cluster' && CLUSTER_ONLY_ROLES.includes(newRole)) return;
		if (assignments.some((a) => a.role === newRole && a.scope === newScope)) return;
		assignments = [...assignments, { role: newRole, scope: newScope }];
	}

	function removeAssignment(i: number) {
		assignments = assignments.filter((_, j) => j !== i);
	}

	const assignmentsChanged = $derived(JSON.stringify(assignments) !== JSON.stringify(initial));

	async function save() {
		error = null;
		const name = username.trim();
		if (creating && !name) {
			error = t('korisnici.imeObavezno');
			return;
		}
		if (!ldap && (creating || password !== '') && password.length < MIN_PASSWORD) {
			error = t('korisnici.lozinkaKratka');
			return;
		}
		busy = true;
		try {
			if (creating) {
				await api.createUser({ username: name, displayName: displayName.trim(), password });
				created = true;
			} else if (!isNew && !ldap) {
				const req: { displayName?: string; password?: string; disabled?: boolean } = {};
				if (displayName.trim() !== (user?.displayName ?? '')) req.displayName = displayName.trim();
				if (password !== '') req.password = password;
				if (disabled !== user?.disabled) req.disabled = disabled;
				if (Object.keys(req).length > 0) await api.updateUser(name, req);
			}
			if (isNew ? assignments.length > 0 : assignmentsChanged) {
				await api.setAssignments(name, assignments);
			}
			onsaved(t(isNew ? 'korisnici.stvoren' : 'korisnici.spremljen', { ime: name }));
		} catch (e) {
			error = describe(e);
		} finally {
			// lozinka ne ostaje u stanju obrasca ni kad spremanje ne uspije
			password = '';
			busy = false;
		}
	}

	async function remove() {
		confirmDelete = false;
		busy = true;
		error = null;
		try {
			await api.deleteUser(username);
			onsaved(t('korisnici.obrisan', { ime: username }));
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function resetTotp() {
		confirmTotp = false;
		busy = true;
		error = null;
		try {
			await api.resetTotp(username);
			onsaved(t('korisnici.totpResetiran', { ime: username }));
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && !confirmDelete && !confirmTotp && !sshKeyOpen) onclose();
	}
</script>

<svelte:window {onkeydown} />

<div class="scrim" use:portal>
	<div class="sh wrap">
		<div class="box" role="dialog" aria-modal="true" aria-labelledby="user-title" use:focusTrap>
			<div class="hd">
				<h2 id="user-title">{isNew ? t('korisnici.noviNaslov') : t('korisnici.naslovKorisnik', { ime: username })}</h2>
				<button type="button" class="x" aria-label={t('potvrda.odustani')} onclick={onclose}>×</button>
			</div>
			<!-- u načinu „prikaži kao“ samo pregled (modal je izvan fieldseta Postavki) -->
			<fieldset class="bare" disabled={viewingAs(session.me)} data-testid="user-modal-form">
			<form
				autocomplete="off"
				onsubmit={(e) => {
					e.preventDefault();
					save();
				}}
			>
				<div class="field">
					<label for="um-user">{t('korisnici.korisnik')}</label>
					<input
						id="um-user"
						type="text"
						spellcheck="false"
						disabled={!creating}
						data-autofocus={creating ? '' : undefined}
						bind:value={username}
					/>
				</div>
				<div class="field">
					<label for="um-name">{t('korisnici.ime')}</label>
					<input
						id="um-name"
						type="text"
						disabled={ldap}
						data-autofocus={!creating && !ldap ? '' : undefined}
						bind:value={displayName}
					/>
				</div>
				{#if ldap}
					<div class="field">
						<span class="lbl">{t('korisnici.izvorLdap')}</span>
						<div class="mu small">{t('korisnici.ldapGrupe', { grupe: user?.groups.join(', ') || '-' })}</div>
					</div>
				{:else}
					<div class="field">
						<label for="um-pass">{t('korisnici.lozinka')}</label>
						<input
							id="um-pass"
							type="password"
							autocomplete="new-password"
							placeholder={creating ? t('korisnici.lozinkaNova') : t('korisnici.lozinkaZadrzi')}
							bind:value={password}
						/>
					</div>
					{#if !isNew}
						<div class="field">
							<span class="lbl">{t('korisnici.totp')}</span>
							<div class="row">
								<span class="mu small">{user?.mfa ? t('korisnici.totpUpisan') : t('korisnici.totpNije')}</span>
								{#if user?.mfa}
									<button type="button" class="link" disabled={busy} onclick={() => (confirmTotp = true)}
										>{t('korisnici.resetirajTotp')}</button
									>
								{/if}
							</div>
						</div>
						{#if !isSelf}
							<label class="check"><input type="checkbox" bind:checked={disabled} /> {t('korisnici.onemogucen')}</label>
						{/if}
					{/if}
				{/if}

				{#if !isNew && !isBreakglass(username)}
					<div class="field">
						<span class="lbl">{t('sshKljuc.naslov')}</span>
						<div class="row">
							<span class="mu small">{hasSshKey ? t('sshKljuc.ima') : t('sshKljuc.nema')}</span>
							<button type="button" class="link" disabled={busy} onclick={() => (sshKeyOpen = true)}
								>{t('sshKljuc.uredi')}</button
							>
						</div>
					</div>
				{/if}

				<h3 class="s">{t('korisnici.izravneDodjele')}</h3>
				<table class="tight">
					<tbody>
						{#each assignments as a, i (a.role + a.scope)}
							<tr>
								<td>{grantText(roles, a)}</td>
								<td class="act">
									<button type="button" class="link" onclick={() => removeAssignment(i)}>{t('korisnici.ukloni')}</button>
								</td>
							</tr>
						{:else}
							<tr><td class="mu">{t('korisnici.nema')}</td></tr>
						{/each}
					</tbody>
				</table>
				<div class="add">
					<div class="sel">
						<label for="um-role">{t('korisnici.uloga')}</label>
						<select id="um-role" bind:value={newRole}>
							{#each roleChoices as r (r.id)}<option value={r.id}>{displayRoleName(r.id, r.name)}</option>{/each}
						</select>
					</div>
					<div class="sel">
						<label for="um-scope">{t('korisnici.opseg')}</label>
						<select id="um-scope" bind:value={newScope}>
							{#each scopes as s (s.value)}<option value={s.value}>{s.label}</option>{/each}
						</select>
					</div>
					<button type="button" class="link" onclick={addAssignment}>{t('korisnici.dodajDodjelu')}</button>
				</div>

				{#if ldap}
					{#if inherited.length}
						<h3 class="s">{t('korisnici.izGrupa')}</h3>
						<ul class="inh">
							{#each inherited as g, i (i)}
								<li>{grantText(roles, g)} <span class="mu">({originText(g.origin)})</span></li>
							{/each}
						</ul>
					{/if}
					<p class="mu small note-ldap">{t('korisnici.ldapDodjele')}</p>
				{/if}

				{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}

				<div class="btns">
					<Btn variant="primary" type="submit" disabled={busy}>{t('korisnici.spremi')}</Btn>
					<Btn onclick={onclose}>{t('potvrda.odustani')}</Btn>
					{#if !isNew && !isSelf}
						<span class="sp"></span>
						<Btn variant="danger" disabled={busy} onclick={() => (confirmDelete = true)}>{t('korisnici.obrisi')}</Btn>
					{/if}
				</div>
			</form>
			</fieldset>
		</div>
	</div>
</div>

<Confirm
	open={confirmDelete}
	message={ldap ? t('korisnici.obrisiLdapPotvrda', { ime: username }) : t('korisnici.obrisiPotvrda', { ime: username })}
	confirmLabel={t('korisnici.obrisiPotvrdi')}
	onconfirm={remove}
	oncancel={() => (confirmDelete = false)}
/>

{#if sshKeyOpen}
	<SshKeyDialog
		title={t('sshKljuc.korisnika', { ime: username })}
		load={() => api.userSshKey(username)}
		save={(k) => api.setUserSshKey(username, k)}
		remove={() => api.deleteUserSshKey(username)}
		{self}
		onclose={closeSshKey}
	/>
{/if}

<Confirm
	open={confirmTotp}
	message={t('korisnici.totpPotvrda', { ime: username })}
	confirmLabel={t('korisnici.resetirajTotp')}
	onconfirm={resetTotp}
	oncancel={() => (confirmTotp = false)}
/>

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 40;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
		overflow: auto;
	}

	.wrap {
		max-width: 620px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
		max-height: calc(100vh - 40px);
		overflow: auto;
	}

	.hd {
		display: flex;
		justify-content: space-between;
		align-items: baseline;
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	h2 {
		font: 600 26px/1.1 var(--cond);
	}

	h3 {
		margin-top: 14px;
	}

	.x {
		background: none;
		border: 0;
		font-size: 22px;
		line-height: 1;
		cursor: pointer;
		color: var(--mu);
	}

	.lbl {
		font-size: 13px;
	}

	.small {
		font-size: 12.5px;
	}

	.row {
		display: flex;
		gap: 12px;
		align-items: baseline;
	}

	.check {
		margin: 6px 0;
	}

	.add {
		display: flex;
		gap: 10px;
		align-items: end;
		flex-wrap: wrap;
		margin-top: 10px;
	}

	.sel {
		display: grid;
		gap: 4px;
		font-size: 12px;
	}

	.sel select {
		min-width: 180px;
	}

	.act {
		text-align: end;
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

	.inh {
		font-size: 12.5px;
		padding-inline-start: 18px;
	}

	.note-ldap {
		margin-top: 10px;
	}

	.msg {
		margin: 12px 0 0;
	}

	.btns {
		display: flex;
		gap: 10px;
		margin-top: 18px;
		align-items: center;
	}

	.sp {
		flex: 1;
	}
</style>
