<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type BackupTarget, type Keep, type NodeSummary } from '#lib/api.ts';
	import { DEFAULT_KEEP, RETENTION } from '#lib/backup/backup.ts';
	import CredentialsForm from '#lib/backup/CredentialsForm.svelte';
	import ControllerBackup from '#lib/settings/ControllerBackup.svelte';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import { copyText, sshFingerprint } from '#lib/nodes/nodes.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';
	import Slider from '#lib/ui/Slider.svelte';

	type TargetType = 's3' | 'rest' | 'sftp';
	const TYPES: TargetType[] = ['s3', 'rest', 'sftp'];
	/** ključevi koje restic čita za tip cilja; SFTP koristi SSH ključ noda, bez vjerodajnica */
	const SUGGESTED: Record<TargetType, string[]> = {
		s3: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'],
		rest: ['RESTIC_REST_USERNAME', 'RESTIC_REST_PASSWORD'],
		sftp: []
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
	let readerKeys = $state<string[]>([]);

	/** SFTP: host ključ iz probe; sprema se tek kad korisnik potvrdi otisak */
	let probe = $state<{ url: string; fingerprint: string; hostKey: string } | null>(null);
	let probeConfirmed = $state(false);
	let probeBusy = $state(false);
	let probeError = $state<string | null>(null);

	let targetBusy = $state(false);
	let targetMsg = $state<string | null>(null);
	let targetJob = $state<string | null>(null);
	let targetError = $state<string | null>(null);
	let keepBusy = $state(false);
	let keepMsg = $state<string | null>(null);
	let keepError = $state<string | null>(null);
	let jobError = $state<string | null>(null);
	/** SHA256 otisak potvrđenog host ključa (računa se u pregledniku, kao ssh-keygen -lf) */
	let hostKeyFp = $state<string | null>(null);
	/** prune briše snimke izvan retencije: traži se potvrda u stranici */
	let confirmPrune = $state(false);
	/** isključivanje offsitea traži potvrdu u stranici */
	let confirmOff = $state(false);

	$effect(() => {
		load();
	});

	function adopt(tgt: BackupTarget | null) {
		saved = tgt;
		type = known(tgt?.type) ?? 's3';
		url = tgt?.url ?? '';
		inCluster = tgt?.offsiteInCluster ?? false;
		keep = { ...(tgt?.defaults ?? DEFAULT_KEEP) };
		probe = null;
		probeConfirmed = false;
	}

	async function load() {
		loadError = null;
		try {
			// vjerodajnice svih nodeova jednim zahtjevom (i za 100+ nodeova)
			const [tgt, ns, admin, keys, reader] = await Promise.all([
				api.backupTarget(),
				api.nodes(),
				api.adminCredentials(),
				api.allNodeCredentials(),
				api.readerCredentials()
			]);
			adopt(tgt);
			nodes = ns;
			nodeKeys = keys;
			adminKeys = admin.keys;
			readerKeys = reader?.keys ?? [];
			loaded = true;
		} catch (e) {
			loadError = describe(e);
		}
	}

	const prefixOk = $derived(url.trim() === '' || url.trim().startsWith(`${type}:`));
	/** host ključ za spremanje: potvrđen iz probe za ovu adresu, ili spremljen ako se adresa nije mijenjala */
	const hostKey = $derived(
		type !== 'sftp'
			? null
			: probe && probeConfirmed && probe.url === url.trim()
				? probe.hostKey
				: saved?.type === 'sftp' && saved.url === url.trim()
					? (saved.sftpHostKey ?? null)
					: null
	);
	const targetDirty = $derived(
		url.trim() !== (saved?.url ?? '') ||
			type !== (saved?.type ?? 's3') ||
			inCluster !== (saved?.offsiteInCluster ?? false) ||
			(type === 'sftp' && hostKey !== null && hostKey !== (saved?.sftpHostKey ?? null))
	);
	const keepDirty = $derived(
		saved !== null && (Object.keys(RETENTION) as (keyof Keep)[]).some((k) => keep[k] !== saved!.defaults[k])
	);
	const savedType = $derived(known(saved?.type) ?? type);

	$effect(() => {
		const key = hostKey;
		hostKeyFp = null;
		if (key) sshFingerprint(key).then((fp) => (hostKeyFp = key === hostKey ? fp : hostKeyFp));
	});

	async function put(next: BackupTarget): Promise<{ commit: string; jobId: string }> {
		const r = await api.putBackupTarget(next);
		saved = next;
		return r;
	}

	async function probeSftp() {
		probeBusy = true;
		probeError = null;
		probe = null;
		probeConfirmed = false;
		const u = url.trim();
		try {
			const r = await api.probeBackupTarget(u);
			probe = { url: u, ...r };
		} catch (e) {
			probeError = describe(e);
		} finally {
			probeBusy = false;
		}
	}

	async function saveTarget() {
		targetBusy = true;
		targetMsg = null;
		targetJob = null;
		targetError = null;
		try {
			const r = await put({
				type,
				url: url.trim(),
				defaults: saved?.defaults ?? { ...DEFAULT_KEEP },
				offsiteInCluster: inCluster,
				sftpHostKey: hostKey
			});
			targetMsg = t('postavke.spremljeno', { commit: short(r.commit) });
			toast(targetMsg);
			targetJob = r.jobId;
		} catch (e) {
			targetError = describe(e);
		} finally {
			targetBusy = false;
		}
	}

	/** „isključeno“: miče cilj iz cluster.yml; lokalni backupi rade dalje */
	async function turnOff() {
		confirmOff = false;
		targetBusy = true;
		targetMsg = null;
		targetJob = null;
		targetError = null;
		try {
			const r = await api.removeBackupTarget();
			adopt(null);
			if (r) {
				targetMsg = t('postavke.iskljucenoFoot', { commit: short(r.commit) });
				targetJob = r.jobId;
			}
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
			const r = await put({ ...saved, defaults: { ...keep } });
			keepMsg = t('postavke.spremljeno', { commit: short(r.commit) });
			toast(keepMsg);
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

	/** ishod kopiranja javlja toast (`copyText`) */
	async function copyKey(n: NodeSummary) {
		if (n.backupSshKey) await copyText(n.backupSshKey);
	}

	const retention: { key: keyof Keep; label: string }[] = [
		{ key: 'local', label: 'backup.zadrziLokalno' },
		{ key: 'daily', label: 'backup.zadrziDnevno' },
		{ key: 'weekly', label: 'backup.zadrziTjedno' },
		{ key: 'monthly', label: 'backup.zadrziMjesecno' }
	];
</script>

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
	<div class="btns retry"><Btn onclick={load}>{t('greska.ponovi')}</Btn></div>
{:else if !loaded}
	<p class="mu">{t('backup.ucitavam')}</p>
{:else}
	<p class="intro mu">
		{t('postavke.uvod')}
		{#if saved}<br />{t('postavke.metaCilj')} <b>{saved.url}</b>{/if}
	</p>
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
				{#if type === 'sftp'}
					<div class="field">
						<span class="flabel">{t('postavke.sftpHostKljuc')}</span>
						<div class="hk">
							{#if probe && probe.url === url.trim()}
								<code class="fp" aria-label={t('postavke.sftpHostKljuc')}>{probe.fingerprint}</code>
								<p class="small mu">{t('postavke.sftpOtisakProvjeri')}</p>
								<label class="check">
									<input type="checkbox" bind:checked={probeConfirmed} />
									<span>{t('postavke.sftpPotvrdi')}</span>
								</label>
							{:else if hostKey}
								<p class="small ok-t">{t('postavke.sftpOtisakSpremljen', { otisak: hostKeyFp ?? hostKey.split(' ')[0] })}</p>
							{:else}
								<p class="small mu">{t('postavke.sftpOtisakPrije')}</p>
							{/if}
							<div>
								<Btn disabled={probeBusy || !url.trim() || !prefixOk} onclick={probeSftp}>{t('postavke.sftpProba')}</Btn>
							</div>
							{#if probeError}<div class="note bad" role="alert">{probeError}</div>{/if}
						</div>
					</div>
					<div class="note bad" role="note">{t('postavke.sftpBezRazdvajanja')}</div>
				{/if}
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
				{#if saved}
					<div class="field">
						<span class="flabel">{t('postavke.iskljuci')}</span>
						<div class="off">
							{#if confirmOff}
								<div class="note bad">
									{t('postavke.iskljuciOpis')}
									<div class="btns">
										<Btn variant="danger" disabled={targetBusy} onclick={turnOff}>{t('postavke.iskljuciDa')}</Btn>
										<Btn onclick={() => (confirmOff = false)}>{t('potvrda.odustani')}</Btn>
									</div>
								</div>
							{:else}
								<Btn disabled={targetBusy} onclick={() => (confirmOff = true)}>{t('postavke.iskljuci')}</Btn>
							{/if}
						</div>
					</div>
				{/if}
				{#snippet foot()}
					<span
						>{targetMsg ?? t('postavke.ciljFoot')}{#if targetJob}
							· <a class="u" href="/jobs/{targetJob}">{t('posao.otvori')}</a>{/if}</span
					>
					<Btn
						variant="dark"
						disabled={targetBusy || !targetDirty || url.trim() === '' || !prefixOk || (type === 'sftp' && !hostKey)}
						onclick={saveTarget}>{targetBusy ? t('servis.spremam') : t('postavke.spremiCilj')}</Btn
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
			{#if savedType === 'sftp'}
				<Panel legend={t('postavke.sftpKljuceviNodeova')} sub={t('postavke.sftpKljuceviPod')}>
					<p class="mu small">{t('postavke.sftpKljucNodaOpis')}</p>
					{#each nodes as n (n.name)}
						<div class="node">
							<h4>
								{n.name} <span class="mu">{n.address}</span>
								{#if n.backupSshKey}
									<button type="button" class="link" onclick={() => copyKey(n)}
										>{t('postavke.kopiraj')}</button
									>
								{/if}
							</h4>
							{#if n.backupSshKey}
								<code class="pub" aria-label={t('postavke.sftpKljucNoda', { node: n.name })}>{n.backupSshKey}</code>
							{:else}
								<p class="mu small">{t('postavke.sftpKljucaNema')}</p>
							{/if}
						</div>
					{:else}
						<p class="empty">{t('postavke.nemaNodeova')}</p>
					{/each}
				</Panel>
				<div class="note info">{t('postavke.sftpBezVjerodajnica')}</div>
			{:else}
				<Panel legend={t('postavke.vjerodajniceNodeova')} sub={t('postavke.samoUpis')}>
					<p class="mu small">{t('postavke.vjerodajniceOpis')}</p>
					{#each nodes as n (n.name)}
						<div class="node">
							<h4>{n.name} <span class="mu">{n.address}</span></h4>
							<CredentialsForm
								label={t('postavke.vjerodajniceNoda', { node: n.name })}
								keys={nodeKeys[n.name] ?? []}
								suggested={SUGGESTED[savedType]}
								onsave={(env) => api.putNodeCredentials(n.name, env)}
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
						onsave={(env) => api.putAdminCredentials(env)}
					/>
				</Panel>

				<Panel legend={t('postavke.citacVjerodajnice')} sub={t('postavke.samoUpis')}>
					<p class="mu small">{t('postavke.citacOpis')}</p>
					<CredentialsForm
						label={t('postavke.citacVjerodajnice')}
						keys={readerKeys}
						suggested={SUGGESTED[savedType]}
						onsave={(env) => api.putReaderCredentials(env)}
					/>
				</Panel>
			{/if}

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

			<ControllerBackup />
		</div>
	</div>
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

	.hk {
		display: grid;
		gap: 8px;
	}

	.hk .small {
		margin-bottom: 0;
	}

	.fp {
		font-size: 12px;
		font-weight: 700;
		word-break: break-all;
		padding: 6px 8px;
		border: 2px solid var(--ink);
		background: #fff;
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
		display: flex;
		gap: 6px;
		align-items: baseline;
	}

	h4 span {
		font-weight: 400;
		font-size: 12px;
	}

	.link {
		margin-inline-start: auto;
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12px;
		font-weight: 400;
	}

	.pub {
		display: block;
		font-size: 11.5px;
		word-break: break-all;
		padding: 6px 8px;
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
