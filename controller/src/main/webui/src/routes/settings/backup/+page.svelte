<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type BackupTarget, type Keep, type NodeSummary } from '#lib/api.ts';
	import { DEFAULT_KEEP, RETENTION } from '#lib/backup/backup.ts';
	import CredentialsForm from '#lib/backup/CredentialsForm.svelte';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';
	import Slider from '#lib/ui/Slider.svelte';
	import Tabs from '#lib/ui/Tabs.svelte';

	/** SFTP (sftp:) kontroler odbija dok spaas/node nema SSH ključ i known_hosts noda */
	type TargetType = 's3' | 'rest';
	const TYPES: TargetType[] = ['s3', 'rest'];
	/** ključevi koje restic čita za tip cilja */
	const SUGGESTED: Record<TargetType, string[]> = {
		s3: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'],
		rest: ['RESTIC_REST_USERNAME', 'RESTIC_REST_PASSWORD']
	};

	function known(ty: string | null | undefined): TargetType | null {
		return TYPES.includes(ty as TargetType) ? (ty as TargetType) : null;
	}

	let loaded = $state(false);
	let loadError = $state<string | null>(null);
	let saved = $state<BackupTarget | null>(null);
	let type = $state<TargetType>('s3');
	let url = $state('');
	let inCluster = $state(false);
	let keep = $state<Keep>({ ...DEFAULT_KEEP });
	let nodes = $state<NodeSummary[]>([]);
	let nodeKeys = $state<Record<string, string[]>>({});
	let adminKeys = $state<string[]>([]);

	let targetBusy = $state(false);
	let targetMsg = $state<string | null>(null);
	let targetError = $state<string | null>(null);
	let keepBusy = $state(false);
	let keepMsg = $state<string | null>(null);
	let keepError = $state<string | null>(null);
	let jobError = $state<string | null>(null);
	/** prune briše snimke izvan retencije: traži se potvrda u stranici */
	let confirmPrune = $state(false);

	$effect(() => {
		load();
	});

	function adopt(tgt: BackupTarget | null) {
		saved = tgt;
		type = known(tgt?.type) ?? 's3';
		url = tgt?.url ?? '';
		inCluster = tgt?.offsiteInCluster ?? false;
		keep = { ...(tgt?.defaults ?? DEFAULT_KEEP) };
	}

	async function load() {
		loadError = null;
		try {
			const [tgt, ns, admin] = await Promise.all([api.backupTarget(), api.nodes(), api.adminCredentials()]);
			const keys = await Promise.all(ns.map((n) => api.nodeCredentials(n.name)));
			adopt(tgt);
			nodes = ns;
			nodeKeys = Object.fromEntries(ns.map((n, i) => [n.name, keys[i].keys]));
			adminKeys = admin.keys;
			loaded = true;
		} catch (e) {
			loadError = describe(e);
		}
	}

	const prefixOk = $derived(url.trim() === '' || url.trim().startsWith(`${type}:`));
	const targetDirty = $derived(
		url.trim() !== (saved?.url ?? '') || type !== (saved?.type ?? 's3') || inCluster !== (saved?.offsiteInCluster ?? false)
	);
	const keepDirty = $derived(
		saved !== null && (Object.keys(RETENTION) as (keyof Keep)[]).some((k) => keep[k] !== saved!.defaults[k])
	);

	async function put(next: BackupTarget): Promise<string> {
		const r = await api.putBackupTarget(next);
		saved = next;
		return r.commit;
	}

	async function saveTarget() {
		targetBusy = true;
		targetMsg = null;
		targetError = null;
		try {
			const commit = await put({
				type,
				url: url.trim(),
				defaults: saved?.defaults ?? { ...DEFAULT_KEEP },
				offsiteInCluster: inCluster
			});
			targetMsg = t('postavke.spremljeno', { commit: short(commit) });
		} catch (e) {
			targetError = describe(e);
		} finally {
			targetBusy = false;
		}
	}

	async function saveKeep() {
		if (!saved) return;
		keepBusy = true;
		keepMsg = null;
		keepError = null;
		try {
			const commit = await put({ ...saved, defaults: { ...keep } });
			keepMsg = t('postavke.spremljeno', { commit: short(commit) });
		} catch (e) {
			keepError = describe(e);
		} finally {
			keepBusy = false;
		}
	}

	async function maintenance(kind: 'check' | 'prune') {
		jobError = null;
		try {
			const r = await api.maintenance(kind);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			jobError = describe(e);
		}
	}

	const savedType = $derived(known(saved?.type) ?? type);

	const retention: { key: keyof Keep; label: string }[] = [
		{ key: 'local', label: 'backup.zadrziLokalno' },
		{ key: 'daily', label: 'backup.zadrziDnevno' },
		{ key: 'weekly', label: 'backup.zadrziTjedno' },
		{ key: 'monthly', label: 'backup.zadrziMjesecno' }
	];
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('postavke.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('postavke.naslov')}</h1>
	</div>
	{#if saved}
		<div class="meta">{t('postavke.metaCilj')} <b>{saved.url}</b></div>
	{/if}
</div>

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
	<div class="btns retry"><Btn onclick={load}>{t('greska.ponovi')}</Btn></div>
{:else if !loaded}
	<p class="mu">{t('backup.ucitavam')}</p>
{:else}
	<Tabs tabs={[{ id: 'backup', label: t('postavke.karticaBackup') }]} active="backup">
		<p class="intro mu">{t('postavke.uvod')}</p>
		<div class="g2">
			<div class="stack col">
				<Panel legend={t('postavke.cilj')} sub={t('postavke.ciljPod')}>
					{#if !saved}
						<div class="note">{t('postavke.bezCilja')}</div>
					{/if}
					<div class="field">
						<span class="flabel">{t('postavke.tip')}</span>
						<div class="radio" role="radiogroup" aria-label={t('postavke.tip')}>
							{#each TYPES as ty (ty)}
								<label><input type="radio" name="bt-type" value={ty} bind:group={type} />{t(`postavke.tipovi.${ty}`)}</label>
							{/each}
						</div>
					</div>
					<div class="field">
						<label for="bt-url">{t('postavke.adresa')}<small>{t('postavke.adresaPod')}</small></label>
						<div>
							<input id="bt-url" type="text" spellcheck="false" placeholder={t(`postavke.primjer.${type}`)} bind:value={url} />
							{#if !prefixOk}<p class="err">{t('postavke.krivPrefiks', { tip: type })}</p>{/if}
						</div>
					</div>
					<div class="field">
						<span class="flabel">{t('postavke.offsite')}</span>
						<label class="check">
							<input type="checkbox" bind:checked={inCluster} />
							<span>{t('postavke.uKlasteru')}</span>
						</label>
					</div>
					{#if inCluster}
						<div class="note bad" role="note">{t('postavke.nijeOffsite')}</div>
					{/if}
					{#snippet foot()}
						<span>{targetMsg ?? t('postavke.ciljFoot')}</span>
						<Btn variant="dark" disabled={targetBusy || !targetDirty || url.trim() === '' || !prefixOk} onclick={saveTarget}
							>{targetBusy ? t('servis.spremam') : t('postavke.spremiCilj')}</Btn
						>
					{/snippet}
				</Panel>
				{#if targetError}<div class="note bad" role="alert">{targetError}</div>{/if}

				<Panel legend={t('postavke.retencija')} sub={t('postavke.retencijaPod')}>
					{#each retention as r (r.key)}
						<div class="field">
							<span class="flabel">{t(r.label)}</span>
							<Slider
								bind:value={keep[r.key]}
								min={RETENTION[r.key].min}
								max={RETENTION[r.key].max}
								disabled={!saved}
								ariaLabel={t(r.label)}
							/>
						</div>
					{/each}
					{#snippet foot()}
						<span>{keepMsg ?? (saved ? t('postavke.retencijaFoot') : t('postavke.retencijaBezCilja'))}</span>
						<Btn variant="dark" disabled={keepBusy || !keepDirty} onclick={saveKeep}
							>{keepBusy ? t('servis.spremam') : t('postavke.spremiRetenciju')}</Btn
						>
					{/snippet}
				</Panel>
				{#if keepError}<div class="note bad" role="alert">{keepError}</div>{/if}
			</div>

			<div class="stack col">
				<Panel legend={t('postavke.vjerodajniceNodeova')} sub={t('postavke.samoUpis')}>
					<p class="mu small">{t('postavke.vjerodajniceOpis')}</p>
					{#each nodes as n (n.name)}
						<div class="node">
							<h4>{n.name} <span class="mu">{n.address}</span></h4>
							<CredentialsForm
								label={t('postavke.vjerodajniceNoda', { node: n.name })}
								keys={nodeKeys[n.name] ?? []}
								suggested={SUGGESTED[savedType]}
								onsave={async (env) => (await api.putNodeCredentials(n.name, env)).keys}
							/>
						</div>
					{:else}
						<p class="empty">{t('postavke.nemaNodeova')}</p>
					{/each}
				</Panel>

				<Panel legend={t('postavke.adminVjerodajnice')} sub={t('postavke.samoUpis')}>
					<p class="mu small">{t('postavke.adminOpis')}</p>
					<CredentialsForm
						label={t('postavke.adminVjerodajnice')}
						keys={adminKeys}
						suggested={SUGGESTED[savedType]}
						onsave={async (env) => (await api.putAdminCredentials(env)).keys}
					/>
				</Panel>

				<Panel legend={t('postavke.odrzavanje')}>
					<p class="mu small">{t('postavke.odrzavanjeOpis')}</p>
					<div class="btns">
						<Btn disabled={!saved} onclick={() => maintenance('check')}>{t('postavke.check')}</Btn>
						<Btn variant="danger" disabled={!saved || confirmPrune} onclick={() => (confirmPrune = true)}
							>{t('postavke.prune')}</Btn
						>
					</div>
					{#if confirmPrune}
						<div class="note bad prune">
							<b>{t('postavke.pruneUpozorenje')}</b>
							<div class="btns">
								<Btn
									variant="danger"
									onclick={() => {
										confirmPrune = false;
										maintenance('prune');
									}}>{t('postavke.pruneDa')}</Btn
								>
								<Btn onclick={() => (confirmPrune = false)}>{t('potvrda.odustani')}</Btn>
							</div>
						</div>
					{/if}
					{#if jobError}<div class="note bad job-err" role="alert">{jobError}</div>{/if}
				</Panel>
			</div>
		</div>
	</Tabs>
{/if}

<style>
	.intro {
		font-size: 12.5px;
		max-width: 900px;
		margin-bottom: 22px;
	}

	.col {
		gap: 26px;
	}

	.flabel {
		font-weight: 500;
	}

	.field {
		grid-template-columns: 130px 1fr;
	}

	.small {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.node {
		padding: 12px 0 14px;
		border-top: 1px dashed var(--soft);
	}

	.node:first-of-type {
		border-top: 0;
		padding-top: 0;
	}

	h4 {
		font-size: 13.5px;
		margin-bottom: 8px;
	}

	h4 span {
		font-weight: 400;
		font-size: 12px;
		margin-left: 6px;
	}

	.job-err,
	.prune {
		margin-top: 12px;
	}

	.prune .btns {
		margin-top: 10px;
	}

	.retry {
		margin-top: 16px;
	}
</style>
