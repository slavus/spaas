<script lang="ts">
	import { displayRoleName } from '#lib/settings/rbac.ts';
	import { refreshMe } from '#lib/session.svelte.ts';
	import { ConflictError, ForbiddenError, api, describe, type PermView, type RbacRaw, type RoleView } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import { matrixDiff, roleIdFor, roleName } from '#lib/settings/rbac.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import { portal } from '#lib/ui/portal.ts';

	/**
	 * Postavke → Uloge i prava (mockup `setRoles`): matrica pravo × uloga po skupinama. `admin` je zaključan, ugrađene
	 * uloge se ne brišu, vlastite da. Spremanje je jedan commit `rbac.yml` uz `expectedHead`, a prije njega se
	 * prikazuje sažetak promjena (`matrixDiff`). Dok je `rbac.yml` neispravan (403 `RBAC_INVALID`), umjesto matrice je
	 * uređivač teksta za popravak (kontroler ga dopušta samo breakglassu).
	 */
	let head = $state('');
	let perms = $state<PermView[]>([]);
	let saved = $state<RoleView[]>([]);
	let draft = $state<RoleView[]>([]);
	let loaded = $state(false);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	let summaryOpen = $state(false);
	let newName = $state('');

	let raw = $state<RbacRaw | null>(null);
	let rawText = $state('');
	let rawError = $state<string | null>(null);
	let confirmRaw = $state(false);

	const groups = $derived.by(() => {
		const out: { name: string; perms: PermView[] }[] = [];
		for (const p of perms) {
			const last = out[out.length - 1];
			if (last && last.name === p.group) last.perms.push(p);
			else out.push({ name: p.group, perms: [p] });
		}
		return out;
	});
	const diff = $derived(matrixDiff(saved, draft));
	/** opis prava i skupine iz hr.json (kontroler šalje hrvatske nazive, ali tekst za korisnika je samo u prijevodu) */
	const permLabel = (p: PermView) => t(`pravo.opis.${p.id}`);
	const GROUPS: Record<string, string> = { svc: 'servisi', node: 'infrastruktura' };
	const groupLabel = (p: PermView) => t(`uloge.grupa.${GROUPS[p.id.split('.')[0]] ?? 'klaster'}`);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			const v = await api.roles();
			head = v.head;
			perms = v.perms;
			saved = v.roles;
			draft = v.roles.map((r) => ({ ...r, perms: [...r.perms] }));
			raw = null;
			loaded = true;
		} catch (e) {
			if (e instanceof ForbiddenError && e.code === 'RBAC_INVALID') {
				await loadRaw();
			} else {
				error = describe(e);
			}
		}
	}

	async function loadRaw() {
		try {
			raw = await api.rbacRaw();
			rawText = raw.yaml ?? '';
		} catch (e) {
			rawError = describe(e);
		}
	}

	function toggle(role: RoleView, perm: string, on: boolean) {
		const set = new Set(role.perms);
		if (on) set.add(perm);
		else set.delete(perm);
		// prava redom kataloga, kao u odgovoru kontrolera
		role.perms = perms.map((p) => p.id).filter((id) => set.has(id));
	}

	function addRole() {
		const name = newName.trim() || t('uloge.novaIme', { n: draft.length });
		const id = roleIdFor(name, draft.map((r) => r.id));
		draft.push({ id, name, perms: ['svc.view'], builtin: false, locked: false });
		newName = '';
	}

	function removeRole(id: string) {
		draft = draft.filter((r) => r.id !== id);
	}

	function diffText(d: (typeof diff)[number]): string {
		const name = roleName([...draft, ...saved], d.role);
		if (d.deleted) return t('uloge.sazetakObrisana', { uloga: name });
		const parts = [...d.added.map((p) => `+ ${p}`), ...d.removed.map((p) => `− ${p}`)];
		const prefix = d.created ? t('uloge.sazetakNova', { uloga: name }) : name;
		return parts.length ? `${prefix}: ${parts.join(', ')}` : prefix;
	}

	async function save() {
		summaryOpen = false;
		busy = true;
		error = null;
		message = null;
		try {
			const r = await api.saveRoles(
				draft.filter((x) => !x.locked).map((x) => ({ id: x.id, name: x.name, perms: x.perms })),
				head
			);
			toast(t('uloge.spremljeno', { commit: short(r.commit) }));
			await load();
			void refreshMe();
		} catch (e) {
			error = e instanceof ConflictError ? t('greska.konflikt') : describe(e);
		} finally {
			busy = false;
		}
	}

	async function saveRaw() {
		confirmRaw = false;
		if (!raw) return;
		busy = true;
		rawError = null;
		message = null;
		try {
			const r = await api.saveRbacRaw(rawText, raw.head);
			toast(t('uloge.rawSpremljeno', { commit: short(r.commit) }));
			await load();
			void refreshMe();
		} catch (e) {
			rawError = e instanceof ConflictError ? t('greska.konflikt') : describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (summaryOpen && e.key === 'Escape') summaryOpen = false;
	}
</script>

<svelte:window {onkeydown} />

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}

{#if raw || rawError}
	<div class="note bad msg">
		<b>{t('uloge.rawNeispravan')}</b>
		{#if raw?.invalid}{raw.invalid}{/if}
	</div>
	{#if raw}
		<label class="rawlbl" for="rbac-raw">{t('uloge.rawNaslov')}</label>
		<textarea id="rbac-raw" class="ed" spellcheck="false" bind:value={rawText}></textarea>
		<div class="btns top">
			<Btn variant="primary" disabled={busy} onclick={() => (confirmRaw = true)}>{t('uloge.rawSpremi')}</Btn>
		</div>
	{/if}
	{#if rawError}<div class="note bad msg" role="alert">{rawError}</div>{/if}
	<p class="mu small">{t('uloge.rawOpis')}</p>
{:else if loaded}
	<div class="scroll">
		<table class="tight matrix">
			<thead>
				<tr>
					<th>{t('uloge.pravo')}</th>
					{#each draft as r (r.id)}
						<th>
							{displayRoleName(r.id, r.name)}
							{#if r.locked}
								<div class="lock">{t('uloge.zakljucano')}</div>
							{:else if r.builtin}
								<div class="lock">{t('uloge.ugradena')}</div>
							{:else}
								<div><button type="button" class="link" onclick={() => removeRole(r.id)}>{t('uloge.obrisi')}</button></div>
							{/if}
						</th>
					{/each}
				</tr>
			</thead>
			<tbody>
				{#each groups as g (g.name)}
					<tr class="grp"><td colspan={draft.length + 1}>{groupLabel(g.perms[0])}</td></tr>
					{#each g.perms as p (p.id)}
						<tr>
							<td><b class="nm">{permLabel(p)}</b><div class="mu id">{p.id}</div></td>
							{#each draft as r (r.id)}
								<td>
									<input
										type="checkbox"
										aria-label="{displayRoleName(r.id, r.name)}: {p.id}"
										checked={r.perms.includes(p.id)}
										disabled={r.locked || busy}
										onchange={(e) => toggle(r, p.id, e.currentTarget.checked)}
									/>
								</td>
							{/each}
						</tr>
					{/each}
				{/each}
			</tbody>
		</table>
	</div>

	<div class="btns top">
		<Btn variant="primary" disabled={busy || diff.length === 0} onclick={() => (summaryOpen = true)}>{t('uloge.spremi')}</Btn>
		<input class="nova" type="text" aria-label={t('uloge.novaImePolje')} placeholder={t('uloge.novaImePolje')} bind:value={newName} />
		<button type="button" class="link" disabled={busy} onclick={addRole}>{t('uloge.nova')}</button>
	</div>

	<div class="note info msg">{t('uloge.napomena')}</div>
{/if}

{#if summaryOpen}
	<div class="scrim" use:portal>
		<div class="sh box-wrap">
			<div class="box" role="alertdialog" aria-modal="true" aria-labelledby="roles-sum">
				<p id="roles-sum">{t('uloge.sazetak')}</p>
				<ul>
					{#each diff as d (d.role)}<li>{diffText(d)}</li>{/each}
				</ul>
				<div class="btns">
					<Btn variant="primary" onclick={save}>{t('uloge.spremiPotvrdi')}</Btn>
					<Btn onclick={() => (summaryOpen = false)}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<Confirm
	open={confirmRaw}
	message={t('uloge.rawPotvrda')}
	confirmLabel={t('uloge.rawSpremiPotvrdi')}
	onconfirm={saveRaw}
	oncancel={() => (confirmRaw = false)}
/>

<style>
	.scroll {
		overflow-x: auto;
	}

	.matrix td,
	.matrix th {
		text-align: center;
		padding: 7px 8px;
	}

	.matrix td:first-child,
	.matrix th:first-child {
		text-align: start;
	}

	.matrix input {
		width: 16px;
		height: 16px;
		accent-color: var(--ink);
	}

	.matrix tr.grp td {
		font-weight: 700;
		background: #eef0f3;
		text-align: start;
	}

	.lock {
		color: var(--mu);
		font-size: 12px;
		font-weight: 400;
	}

	.nm {
		font-weight: 500;
	}

	.id {
		font-size: 11px;
	}

	.small {
		font-size: 12.5px;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 11.5px;
		font-weight: 400;
	}

	.top {
		margin-top: 18px;
		align-items: center;
	}

	.nova {
		max-width: 200px;
	}

	.msg {
		margin: 12px 0;
	}

	.rawlbl {
		display: block;
		font-size: 13px;
		margin: 12px 0 6px;
	}

	textarea.ed {
		width: 100%;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
	}

	.box-wrap {
		max-width: 520px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px 20px;
	}

	.box p {
		font-size: 14px;
		margin-bottom: 10px;
	}

	.box ul {
		font-size: 13px;
		margin-block: 0 18px;
		margin-inline: 18px 0;
	}
</style>
