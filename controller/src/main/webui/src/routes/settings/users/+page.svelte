<script lang="ts">
	import { onDestroy } from 'svelte';
	import { ApiError, api, describe, type RoleView, type UserView } from '#lib/api.ts';
	import { isBreakglass } from '#lib/access.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session, refreshMe } from '#lib/session.svelte.ts';
	import { grantText, loadServiceFacts, originText, scopeOptions, teamsFrom, type ServiceFacts } from '#lib/settings/rbac.ts';
	import UserModal from '#lib/settings/UserModal.svelte';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Postavke → Korisnici (mockup `setUsers`): lokalni korisnici, breakglass i poznati LDAP korisnici s ulogama
	 * (izravno i iz grupa, s porijeklom). Korisnik bez uloga se ne može prijaviti. „Sinkroniziraj LDAP sada“ je posao;
	 * ishod se prikazuje kao poruka, a sinkronizacija iznad praga nestalih korisnika traži potvrdu (prisilno).
	 */
	let users = $state<UserView[] | null>(null);
	let roles = $state<RoleView[]>([]);
	let facts = $state<ServiceFacts>({ names: [], specs: [] });
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	/** undefined: zatvoren; null: novi korisnik */
	let editing = $state<UserView | null | undefined>(undefined);

	let syncing = $state(false);
	/** strojni kodovi ishoda LDAP sinkronizacije (job.code) */
	const SYNC_THRESHOLD = 'LDAP_SYNC_THRESHOLD';
	const SYNC_EMPTY = 'LDAP_SYNC_EMPTY';
	let syncResult = $state<{ ok: boolean; text: string; jobId: string; code: string | null } | null>(null);
	let confirmForce = $state(false);

	const scopes = $derived(
		scopeOptions(
			facts.names,
			teamsFrom(
				facts.specs,
				(users ?? []).flatMap((u) => u.grants.map((g) => g.scope))
			)
		)
	);
	/** sinkronizacija je stala na pragu nestalih korisnika: nudi se prisilna, uz potvrdu */
	const canForce = $derived(
		syncResult !== null && !syncResult.ok && (syncResult.code === SYNC_THRESHOLD || syncResult.code === SYNC_EMPTY)
	);
	/** LDAP nije vratio nikoga: prisilna sinkronizacija onemogućuje sve, uz izričitu potvrdu */
	const forceEmpty = $derived(syncResult?.code === SYNC_EMPTY);

	$effect(() => {
		load();
		api.roles().then(
			(r) => (roles = r.roles),
			() => (roles = [])
		);
		loadServiceFacts().then(
			(f) => (facts = f),
			() => undefined
		);
	});

	async function load() {
		try {
			users = await api.users();
		} catch (e) {
			error = describe(e);
		}
	}

	function saved(msg: string) {
		editing = undefined;
		message = msg;
		error = null;
		load();
		void refreshMe();
	}

	const POLL_MS = 1000;
	const MAX_POLLS = 600;

	/** stranica je napuštena: praćenje posla sinkronizacije prestaje (bez zahtjeva i stanja nakon izlaska) */
	let destroyed = false;
	onDestroy(() => (destroyed = true));

	async function sync(force: boolean, confirmEmpty = false) {
		confirmForce = false;
		syncing = true;
		syncResult = null;
		message = null;
		error = null;
		try {
			const { jobId } = await api.syncLdap(force, confirmEmpty);
			for (let i = 0; i < MAX_POLLS; i++) {
				if (destroyed) return;
				const job = await api.job(jobId);
				if (job.status !== 'running') {
					const step = job.steps[job.steps.length - 1];
					syncResult = { ok: job.status === 'ok', text: step?.detail ?? job.status, jobId, code: job.code ?? null };
					break;
				}
				await new Promise((r) => setTimeout(r, POLL_MS));
			}
			if (destroyed) return;
			await load();
		} catch (e) {
			error = e instanceof ApiError ? describe(e) : t('greska.mreza');
		} finally {
			syncing = false;
		}
	}
</script>

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}

{#if users}
	<table class="tight">
		<thead>
			<tr>
				<th>{t('korisnici.korisnik')}</th>
				<th>{t('korisnici.izvor')}</th>
				<th>{t('korisnici.grupe')}</th>
				<th>{t('korisnici.uloge')}</th>
				<th>{t('korisnici.mfa')}</th>
				<th>{t('sshKljuc.stupac')}</th>
				<th>{t('korisnici.zadnjaPrijava')}</th>
				<th></th>
			</tr>
		</thead>
		<tbody>
			{#each users as u (u.source + ':' + u.username)}
				<tr class:off={u.disabled}>
					<td>
						<b class="nm">{u.username}</b>
						{#if u.displayName}<div class="mu sub">{u.displayName}</div>{/if}
					</td>
					<td>
						{#if u.source === 'ldap'}<Chip variant="ghost">{t('korisnici.izvorLdap')}</Chip>{:else}<Chip>{t('korisnici.lokalni')}</Chip>{/if}
					</td>
					<td class="mu small">{u.groups.join(', ') || '-'}</td>
					<td class="small">
						{#each u.grants as g, i (i)}
							<div>
								{grantText(roles, g)}
								{#if originText(g.origin)}<span class="mu">({originText(g.origin)})</span>{/if}
							</div>
						{:else}
							<span class="mu">{t('korisnici.bezUloga')}</span>
						{/each}
					</td>
					<td>
						{#if u.source === 'ldap'}<span class="mu">{t('korisnici.izvorLdap')}</span>{:else}{u.mfa
								? t('korisnici.totp')
								: t('korisnici.ne')}{/if}
					</td>
					<td class="small">{u.hasSshKey ? t('sshKljuc.da') : '-'}</td>
					<td class="mu">
						{#if u.disabled}
							{u.source === 'ldap' ? t('korisnici.onemogucenLdap') : t('korisnici.onemogucen')}
						{:else}
							{u.lastLogin ? when(u.lastLogin) : t('korisnici.nikad')}
						{/if}
					</td>
					<td class="act">
						{#if isBreakglass(u.username)}
							<span class="mu small">{t('korisnici.ugradeni')}</span>
						{:else}
							<!-- poveznica, ne gumb: ostaje upotrebljiva i u onemogućenom fieldsetu „prikaži kao“ (modal je tada samo pregled) -->
							<a
								class="link"
								href="/settings/users?u={encodeURIComponent(u.username)}"
								onclick={(e) => {
									e.preventDefault();
									message = null;
									editing = u;
								}}>{t('korisnici.uredi')}</a
							>
						{/if}
					</td>
				</tr>
			{/each}
		</tbody>
	</table>
{/if}

<div class="btns top">
	<Btn variant="dark" onclick={() => ((message = null), (editing = null))}>{t('korisnici.dodaj')}</Btn>
	<button type="button" class="link" disabled={syncing} onclick={() => sync(false)}>{t('korisnici.sinkroniziraj')}</button>
	{#if syncing}<span class="mu small">{t('korisnici.sinkroniziram')}</span>{/if}
</div>

{#if syncResult}
	<div class="note msg {syncResult.ok ? 'info' : 'bad'}" role="status">
		<b>{syncResult.ok ? t('korisnici.sinkronizirano') : t('korisnici.sinkronizacijaPala')}</b>
		{syncResult.text}
		<a class="u" href="/jobs/{syncResult.jobId}">{t('korisnici.posao')}</a>
		{#if canForce}
			<div class="force">
				<button type="button" class="link" disabled={syncing} onclick={() => (confirmForce = true)}>{t('korisnici.prisilno')}</button>
			</div>
		{/if}
	</div>
{/if}

<div class="note info msg">{t('korisnici.napomena')}</div>

{#if editing !== undefined}
	<UserModal
		user={editing}
		{roles}
		{scopes}
		self={session.me?.username ?? ''}
		onclose={() => (editing = undefined)}
		onsaved={saved}
	/>
{/if}

<Confirm
	open={confirmForce}
	message={forceEmpty ? t('korisnici.prisilnoPraznoPotvrda') : t('korisnici.prisilnoPotvrda')}
	confirmLabel={t('korisnici.prisilnoPotvrdi')}
	onconfirm={() => sync(true, forceEmpty)}
	oncancel={() => (confirmForce = false)}
/>

<style>
	.off {
		opacity: 0.5;
	}

	.nm {
		font-weight: 500;
	}

	.sub {
		font-size: 11.5px;
	}

	.small {
		font-size: 12.5px;
	}

	.act {
		text-align: right;
		white-space: nowrap;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
	}

	.top {
		margin-top: 18px;
		align-items: center;
	}

	.msg {
		margin: 12px 0;
	}

	.force {
		margin-top: 6px;
	}

	.force .link {
		padding: 0;
	}
</style>
