<script lang="ts">
	import { api, describe, type AuditEntry } from '#lib/api.ts';
	import { canCluster } from '#lib/access.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';

	/**
	 * Postavke → Audit log (mockup `setAudit`, pravo `audit.view`): filteri korisnika, radnje i teksta, tablica od
	 * najnovijeg, „učitaj starije“ (`before` = `next` prethodne stranice) i stanje lanca sažetaka.
	 */
	let user = $state('');
	let action = $state('');
	let q = $state('');
	let entries = $state<AuditEntry[]>([]);
	let next = $state<number | null>(null);
	let loaded = $state(false);
	let actions = $state<string[]>([]);
	let users = $state<string[]>([]);
	let chain = $state<{ ok: boolean; brokenAt: number | null } | null>(null);
	let error = $state<string | null>(null);
	let busy = $state(false);

	/** korisnici u filteru: popis korisnika (uz `users.manage`) i svi viđeni u logu */
	const userOptions = $derived([...new Set([...users, ...entries.map((e) => e.username)])].sort((a, b) => a.localeCompare(b)));

	$effect(() => {
		api.auditActions().then(
			(a) => (actions = a),
			(e) => (error = describe(e))
		);
		verify(false);
		if (canCluster(session.me, 'users.manage')) {
			api.users().then(
				(u) => (users = u.map((x) => x.username)),
				() => undefined
			);
		}
	});

	let seq = 0;
	$effect(() => {
		const query = { user, action, q: q.trim() };
		const mine = ++seq;
		// tekst se traži nakon kratke stanke u tipkanju
		const timer = setTimeout(() => void first(query, mine), query.q ? 300 : 0);
		return () => clearTimeout(timer);
	});

	async function first(query: { user: string; action: string; q: string }, mine: number) {
		try {
			const page = await api.audit(query);
			if (mine !== seq) return;
			entries = page.entries;
			next = page.next;
			loaded = true;
			error = null;
		} catch (e) {
			if (mine === seq) error = describe(e);
		}
	}

	async function older() {
		if (next === null) return;
		const mine = seq;
		busy = true;
		try {
			const page = await api.audit({ user, action, q: q.trim(), before: next });
			if (mine !== seq) return;
			entries = [...entries, ...page.entries];
			next = page.next;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function verify(full: boolean) {
		try {
			chain = await api.auditVerify(full);
		} catch (e) {
			error = describe(e);
		}
	}
</script>

<div class="fbar">
	<select aria-label={t('audit.korisnik')} bind:value={user}>
		<option value="">{t('audit.sviKorisnici')}</option>
		{#each userOptions as u (u)}<option value={u}>{u}</option>{/each}
	</select>
	<select aria-label={t('audit.radnja')} bind:value={action}>
		<option value="">{t('audit.sveRadnje')}</option>
		{#each actions as a (a)}<option value={a}>{a}</option>{/each}
	</select>
	<input type="search" aria-label={t('audit.trazi')} placeholder={t('audit.trazi')} bind:value={q} />
</div>

{#if chain}
	<div class="chain" class:bad={!chain.ok} role="status">
		<span>{chain.ok ? t('audit.lanacIspravan') : t('audit.lanacPrekinut', { id: chain.brokenAt ?? '?' })}</span>
		<button type="button" class="link" onclick={() => verify(true)}>{t('audit.provjeriCijeli')}</button>
	</div>
{/if}

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}

{#if loaded}
	<table class="tight">
		<thead>
			<tr>
				<th>{t('audit.vrijeme')}</th>
				<th>{t('audit.korisnik')}</th>
				<th>{t('audit.radnja')}</th>
				<th>{t('audit.objekt')}</th>
			</tr>
		</thead>
		<tbody>
			{#each entries as e (e.id)}
				<tr>
					<td class="mu nw"><time datetime={e.ts}>{when(e.ts)}</time></td>
					<td>{e.username}</td>
					<td>{e.action}</td>
					<td class="mu">
						{#if e.object}<span>{e.object}</span>{/if}
						{#if e.detail}<div class="det">{e.detail}</div>{/if}
						{#if e.ip}<div class="det">{e.ip}</div>{/if}
					</td>
				</tr>
			{:else}
				<tr><td colspan="4" class="mu">{t('audit.prazno')}</td></tr>
			{/each}
		</tbody>
	</table>
	{#if next !== null}
		<div class="btns more">
			<Btn disabled={busy} onclick={older}>{t('audit.starije')}</Btn>
		</div>
	{/if}
{/if}

<p class="mu small">{t('audit.napomena')}</p>

<style>
	.fbar {
		display: flex;
		gap: 10px;
		flex-wrap: wrap;
		margin-bottom: 14px;
	}

	.fbar select,
	.fbar input {
		width: auto;
		min-width: 180px;
	}

	.chain {
		font-size: 12.5px;
		margin-bottom: 12px;
		display: flex;
		gap: 12px;
		align-items: baseline;
	}

	.chain.bad span {
		color: var(--err);
		font-weight: 700;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12px;
		color: var(--mu);
	}

	.nw {
		white-space: nowrap;
	}

	.det {
		font-size: 11.5px;
	}

	.more {
		margin-top: 14px;
	}

	.small {
		font-size: 12.5px;
		margin-top: 14px;
	}

	.msg {
		margin: 12px 0;
	}
</style>
