<script lang="ts">
	import { canCluster, viewingAs } from '../access';
	import { session } from '../session.svelte.ts';
	import {
		api,
		describe,
		type ClusterKey,
		type Fail2banConfig,
		type Jail,
		type NodeSummary,
		type SecurityCheck
	} from '../api';
	import { t } from '../i18n/t';
	import Code from '../ui/Code.svelte';
	import Confirm from '../ui/Confirm.svelte';

	/** Sigurnost noda: provjere (sshd, vatrozid, fail2ban…), blokirane adrese s odblokiranjem i jail.d/spaas.local. */
	interface Props {
		node: NodeSummary;
	}

	let { node }: Props = $props();

	let checks = $state<SecurityCheck[] | null>(null);
	let checksError = $state<string | null>(null);
	let jails = $state<Jail[] | null>(null);
	let jailsError = $state<string | null>(null);
	let config = $state<Fail2banConfig | null>(null);
	let configError = $state<string | null>(null);
	let keys = $state<ClusterKey[]>([]);
	let unbanning = $state<{ jail: string; ip: string } | null>(null);
	let unbanMsg = $state<string | null>(null);
	let unbanError = $state<string | null>(null);

	const banned = $derived((jails ?? []).flatMap((j) => j.banned.map((ip) => ({ jail: j.name, ip }))));

	$effect(() => {
		const name = node.name;
		checks = null;
		jails = null;
		config = null;
		api.security(name).then(
			(s) => (checks = s.checks),
			(e) => (checksError = describe(e))
		);
		loadJails(name);
		api.fail2banConfig(name).then(
			(c) => (config = c),
			(e) => (configError = describe(e))
		);
		api.clusterKeys().then(
			(k) => (keys = k),
			() => (keys = [])
		);
	});

	function loadJails(name: string) {
		jailsError = null;
		api.fail2ban(name).then(
			(j) => (jails = j.jails),
			(e) => (jailsError = describe(e))
		);
	}

	async function unban() {
		const u = unbanning;
		unbanning = null;
		if (!u) return;
		unbanMsg = null;
		unbanError = null;
		try {
			await api.unban(node.name, u.jail, u.ip);
			unbanMsg = t('sigurnost.odbanano', { ip: u.ip });
			loadJails(node.name);
		} catch (e) {
			unbanError = describe(e);
		}
	}

	function label(c: SecurityCheck): string {
		const key = c.id.split('.')[0];
		const l = t(`sigurnost.provjera.${key}`);
		return l.startsWith('sigurnost.') ? c.id : l;
	}

	/** odblokiranje adrese traži cluster.settings (kao i ostale postavke vatrozida); u „prikaži kao“ onemogućeno */
	const mayUnban = $derived(canCluster(session.me, 'cluster.settings'));
</script>

<div class="g2">
	<div>
		<h3 class="s">{t('sigurnost.provjere')}</h3>
		{#if checksError}
			<div class="note bad" role="alert">{checksError}</div>
		{:else if !checks}
			<p class="mu small">{t('sigurnost.ucitavam')}</p>
		{:else}
			{#each checks as c, i (i)}
				<div class="chk">
					<span class={c.ok ? 'ok-t' : 'bad-t'}>{c.ok ? '[x]' : '[!]'}</span>
					<span><b>{label(c)}</b> <span class="mu">{c.detail ?? ''}</span></span>
				</div>
			{/each}
		{/if}

		<h3 class="s gap">{t('sigurnost.kljucevi')} <span class="mu">{t('sigurnost.kljuceviPod')}</span></h3>
		<table class="tight">
			<tbody>
				{#each keys as k (k.name)}
					<tr>
						<td>{k.name}</td>
						<td class="mu">{k.type}{k.bits ? ` ${k.bits}` : ''}</td>
						<td class="mu">{k.control ? t('sigurnost.kontroler') : ''}</td>
					</tr>
				{/each}
			</tbody>
		</table>
		<p class="mu small note-p">{t('sigurnost.kljuceviOpis', { node: node.name })}</p>
	</div>

	<div>
		<h3 class="s">
			{t('sigurnost.f2b')} <span class="mu">{t('sigurnost.f2bPod', { n: banned.length })}</span>
			<button type="button" class="link" onclick={() => loadJails(node.name)}>{t('sigurnost.osvjezi')}</button>
		</h3>
		{#if jailsError}
			<div class="note bad" role="alert">{jailsError}</div>
		{:else if jails}
			<table class="tight">
				<thead><tr><th>{t('sigurnost.ip')}</th><th>{t('sigurnost.jail')}</th><th></th></tr></thead>
				<tbody>
					{#each banned as b (b.jail + b.ip)}
						<tr>
							<td>{b.ip}</td>
							<td class="mu">{b.jail}</td>
							<td class="r">
								{#if mayUnban}
									<button type="button" class="link" disabled={viewingAs(session.me)} onclick={() => (unbanning = b)}
										>{t('sigurnost.odbanaj')}</button
									>
								{/if}
							</td>
						</tr>
					{:else}
						<tr><td class="mu" colspan="3">{t('sigurnost.nemaZabrana')}</td></tr>
					{/each}
				</tbody>
			</table>
		{:else}
			<p class="mu small">{t('sigurnost.ucitavam')}</p>
		{/if}
		{#if unbanMsg}<p class="ok-t small msg" role="status">{unbanMsg}</p>{/if}
		{#if unbanError}<div class="note bad msg" role="alert">{unbanError}</div>{/if}

		<div class="cfg">
			{#if configError}
				<div class="note bad" role="alert">{configError}</div>
			{:else}
				<Code
					title={config?.path ?? '/etc/fail2ban/jail.d/spaas.local'}
					meta={t('sigurnost.config')}
					text={config ? (config.exists ? (config.content ?? '') : t('sigurnost.configNema')) : '…'}
				/>
			{/if}
		</div>
	</div>
</div>

<Confirm
	open={unbanning !== null}
	message={unbanning ? t('sigurnost.potvrdaUnban', { ip: unbanning.ip, jail: unbanning.jail, node: node.name }) : ''}
	confirmLabel={t('sigurnost.potvrdaUnbanDa')}
	onconfirm={unban}
	oncancel={() => (unbanning = null)}
/>

<style>
	h3.s {
		font-size: 13.5px;
		margin-bottom: 8px;
		display: flex;
		gap: 8px;
		align-items: baseline;
	}

	h3.s .mu {
		font-weight: 400;
	}

	h3.gap {
		margin-top: 24px;
	}

	.chk {
		display: grid;
		grid-template-columns: 34px 1fr;
		padding: 7px 0;
		border-bottom: 1px dashed var(--soft);
		font-size: 13px;
	}

	.chk b {
		font-weight: 500;
	}

	.small {
		font-size: 12.5px;
	}

	.note-p {
		margin-top: 8px;
		font-size: 12px;
	}

	.r {
		text-align: end;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
	}

	h3 .link {
		margin-inline-start: auto;
		font-weight: 400;
		color: var(--mu);
	}

	.msg {
		margin-top: 8px;
	}

	.cfg {
		margin-top: 18px;
	}
</style>
