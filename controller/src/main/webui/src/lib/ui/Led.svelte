<script lang="ts">
	interface Props {
		/** skip: radnja namjerno preskočena (npr. backup dok je vraćanje u tijeku), nije isto što i off */
		state?: 'ok' | 'drift' | 'err' | 'warn' | 'off' | 'skip';
		title?: string;
		/** oznaka za testove i E2E (npr. LED načina rada na kućištu) */
		testid?: string;
	}

	let { state = 'off', title, testid }: Props = $props();
</script>

<span class="led {state}" {title} role="img" aria-label={title} data-testid={testid}></span>

<style>
	.led {
		display: inline-block;
		width: 9px;
		height: 9px;
		border-radius: 2px;
		background: #bfc6cd;
		vertical-align: 0;
		/* globalni .err (poruka greške) ima margin-top; LED stanja err ne smije skočiti */
		margin: 0;
	}

	.led.ok {
		background: var(--ok);
		box-shadow: 0 0 6px var(--ok);
	}

	.led.warn {
		background: var(--or);
		box-shadow: 0 0 6px var(--or);
	}

	.led.err {
		background: var(--err);
		box-shadow: 0 0 6px var(--err);
	}

	.led.skip {
		background: transparent;
		box-shadow: inset 0 0 0 2px var(--mu);
	}

	.led.drift {
		background: var(--hi);
		box-shadow: 0 0 6px var(--hi);
	}
</style>
