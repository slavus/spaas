<script lang="ts">
	/** Koraci posla kao u prototipu: [x] gotov, [>] u tijeku, [!] neuspio, [ ] čeka. */
	interface Step {
		name: string;
		status: string;
		detail?: string | null;
	}

	interface Props {
		steps: Step[];
	}

	let { steps }: Props = $props();

	const marks: Record<string, { mark: string; cls: string }> = {
		ok: { mark: '[x]', cls: 'ok' },
		running: { mark: '[>]', cls: 'now' },
		failed: { mark: '[!]', cls: 'bad' }
	};
	const pending = { mark: '[ ]', cls: '' };
</script>

<ul class="steps">
	{#each steps as s, i (i)}
		{@const m = marks[s.status] ?? pending}
		<li class={m.cls}>
			<span class="mk">{m.mark}</span>
			<span>{s.name}{#if s.detail}<b>{s.detail}</b>{/if}</span>
		</li>
	{/each}
</ul>

<style>
	.steps {
		list-style: none;
	}

	li {
		display: grid;
		grid-template-columns: 38px 1fr;
		padding: 7px 0;
		border-bottom: 1px dashed var(--soft);
		font-size: 13px;
		gap: 6px;
	}

	li:last-child {
		border-bottom: 0;
	}

	b {
		display: block;
		font-weight: 400;
		font-size: 12px;
		color: var(--mu);
		overflow-wrap: anywhere;
	}

	.mk {
		color: var(--mu);
	}

	li.ok .mk {
		color: var(--ok);
	}

	li.now .mk {
		color: var(--or);
		animation: blink 1s steps(2) infinite;
	}

	li.bad .mk,
	li.bad b {
		color: var(--err);
	}

	@keyframes blink {
		50% {
			opacity: 0.2;
		}
	}
</style>
