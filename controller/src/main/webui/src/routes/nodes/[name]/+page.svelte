<script lang="ts">
	import { page } from '$app/state';
	import { canCluster, viewingAs } from '#lib/access.ts';
	import {
		api,
		describe,
		type Handshakes,
		type Issue,
		type NodeSummary,
		type OsUpdatesView,
		type ServiceSummary
	} from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import NodeDiscovery from '#lib/nodes/NodeDiscovery.svelte';
	import NodeHardening from '#lib/nodes/NodeHardening.svelte';
	import NodeOverview from '#lib/nodes/NodeOverview.svelte';
	import NodeProfile from '#lib/nodes/NodeProfile.svelte';
	import NodeSecurity from '#lib/nodes/NodeSecurity.svelte';
	import NodeSystem from '#lib/nodes/NodeSystem.svelte';
	import { copyText, duration, osLabel, sshCommand } from '#lib/nodes/nodes.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import { session } from '#lib/session.svelte.ts';
	import LinkTabs from '#lib/ui/LinkTabs.svelte';

	const name = $derived(page.params.name ?? '');
	const tab = $derived(page.url.searchParams.get('tab') ?? '');

	let nodes = $state<NodeSummary[]>([]);
	let services = $state<ServiceSummary[]>([]);
	let issues = $state<Issue[]>([]);
	let handshakes = $state<Handshakes | null>(null);
	let os = $state<OsUpdatesView | null>(null);
	let loaded = $state(false);
	let error = $state<string | null>(null);
	let copied = $state<string | null>(null);

	const node = $derived(nodes.find((n) => n.name === name) ?? null);
	const adopted = $derived(node !== null && node.origin !== 'spaas');
	/** smještaj, ojačavanje i preuzimanje traže node.manage; pregled noda node.view */
	const manage = $derived(canCluster(session.me, 'node.manage'));
	const tabs = $derived.by(() => {
		const base = `/nodes/${name}`;
		const list = [
			{ href: base, label: t('node.kartice.pregled') },
			{
				href: `${base}?tab=system`,
				label: t('node.kartice.sustav'),
				badge: node?.updates?.available ? String(node.updates.available) : null,
				hot: (node?.updates?.security ?? 0) > 0
			},
			{ href: `${base}?tab=security`, label: t('node.kartice.sigurnost') },
			{
				href: `${base}?tab=profile`,
				label: t('node.kartice.profil'),
				badge: node?.profileState === 'drift' ? '!' : null,
				hot: true
			}
		];
		if (adopted && manage) {
			list.push({ href: `${base}?tab=hardening`, label: t('node.kartice.ojacavanje') });
			list.push({ href: `${base}?tab=discovery`, label: t('node.kartice.preuzimanje') });
		}
		return list;
	});
	const active = $derived(tab ? `/nodes/${name}?tab=${tab}` : `/nodes/${name}`);
	const uptime = $derived(
		os?.status?.lastBoot ? duration((Date.now() - new Date(os.status.lastBoot).getTime()) / 1000) : null
	);

	$effect(() => {
		load(name);
	});

	/** `quiet`: osvježavanje nakon spremanja u kartici; kartica ostaje na zaslonu (i njena poruka) */
	async function load(n: string, quiet = false) {
		error = null;
		if (!quiet) loaded = false;
		try {
			// jedan popis za sve nodeove (bez zahtjeva po nodeu); pažnja i handshake ne smiju srušiti stranicu
			const [ns, svcs, iss, hs] = await Promise.all([
				api.nodes(),
				api.services(),
				api.nodeAttention(n).catch(() => [] as Issue[]),
				api.handshakes().catch(() => null)
			]);
			nodes = ns;
			services = svcs.filter((s) => s.node === n);
			issues = iss;
			handshakes = hs;
			loaded = true;
		} catch (e) {
			error = describe(e);
		}
		api.osUpdates(n).then(
			(v) => (os = v),
			() => (os = null)
		);
	}

	let cordonBusy = $state(false);

	/** Cordon je povratan, pa bez potvrde; stanje je odmah vidljivo u zaglavlju (čip i tekst gumba). */
	async function toggleSchedulable() {
		if (!node) return;
		cordonBusy = true;
		error = null;
		try {
			await api.setSchedulable(node.name, node.schedulable === false);
			await load(name, true);
		} catch (e) {
			error = describe(e);
		} finally {
			cordonBusy = false;
		}
	}

	async function copySsh() {
		if (!node) return;
		const cmd = sshCommand(node);
		copied = (await copyText(cmd)) ? t('node.kopirano', { cmd }) : t('node.kopirajRucno', { cmd });
	}
</script>

<div class="ph">
	<div>
		<div class="crumb"><a class="u" href="/nodes">{t('node.mrvice', { ime: name })}</a></div>
		<h1>
			{name}
			{#if node?.edge}<Chip variant="dark">edge</Chip>{/if}
			{#if adopted}<Chip variant="ghost">{t('nodeovi.preuzet')}</Chip>{/if}
			{#if node?.schedulable === false}<Chip variant="drift">{t('smjestaj.iskljucen')}</Chip>{/if}
			{#if node?.busy}<Chip variant="primary">{t('nodeovi.zauzet', { op: node.busy })}</Chip>{/if}
		</h1>
	</div>
	{#if node}
		<div class="meta">
			<b>{node.address}</b>{#if osLabel(node)}, {osLabel(node)}{/if}{#if os?.status?.kernel}, {t('node.kernel', { v: os.status.kernel })}{/if}{#if node.dockerVersion},
				{t('node.docker', { v: '' })}<b>{node.dockerVersion}</b>{/if}{#if uptime}, {t('node.uptime', { v: uptime })}{/if}
		</div>
	{/if}
	<span class="sp"></span>
	{#if node}
		<div class="btns">
			{#if manage}
				<Btn onclick={toggleSchedulable} disabled={cordonBusy || viewingAs(session.me)}
					>{node.schedulable === false ? t('smjestaj.ukljuci') : t('smjestaj.iskljuci')}</Btn
				>
			{/if}
			<Btn onclick={copySsh}>{t('node.kopirajSsh')}</Btn>
		</div>
	{/if}
</div>
{#if copied}<p class="copied mu" role="status"><code>{copied}</code></p>{/if}
{#if node?.schedulable === false}<p class="note place" role="status">{t('smjestaj.stanjeIskljucen')} {t('smjestaj.iskljuciOpis')}</p>{/if}

{#if error}
	<div class="note bad" role="alert">{error}</div>
{:else if !loaded}
	<p class="mu">{t('node.ucitavam')}</p>
{:else if !node}
	<div class="note bad" role="alert">{t('node.nePostoji', { ime: name })}</div>
{:else}
	<LinkTabs {tabs} {active}>
		{#key node.name}
			{#if tab === 'system' || tab === 'security' || tab === 'profile'}
				<!-- ažuriranje OS-a, unban, profili: node.manage; bez njega i u „prikaži kao“ samo za čitanje -->
				<fieldset class="bare" disabled={!manage || viewingAs(session.me)} data-testid="node-tab-ro">
					{#if tab === 'system'}
						<NodeSystem {node} {nodes} />
					{:else if tab === 'security'}
						<NodeSecurity {node} />
					{:else}
						<NodeProfile {node} onsaved={() => load(name, true)} />
					{/if}
				</fieldset>
			{:else if tab === 'hardening' && adopted && manage}
				<NodeHardening node={node.name} />
			{:else if tab === 'discovery' && adopted && manage}
				<NodeDiscovery node={node.name} />
			{:else}
				<NodeOverview
					{node}
					{services}
					{issues}
					handshake={handshakes && node.name in handshakes.ages ? handshakes.ages[node.name] : undefined}
				/>
			{/if}
		{/key}
	</LinkTabs>
{/if}

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	h1 :global(.chip) {
		vertical-align: middle;
		margin-left: 6px;
		font-family: var(--mono);
	}

	.copied {
		margin: -14px 0 16px;
		font-size: 12px;
	}
</style>
