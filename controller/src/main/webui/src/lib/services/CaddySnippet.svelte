<script lang="ts">
	import { t } from '#lib/i18n/t.ts';
	import Code from '#lib/ui/Code.svelte';

	/** Dio Caddyfilea servisa (matcher u wildcard bloku ili vlastiti blok domene), samo za čitanje. */
	interface Props {
		snippet: string;
	}

	let { snippet }: Props = $props();
</script>

<h3 class="s">{t('servis.caddyRuta')}</h3>
<p class="mu desc">{t('servis.caddyOpis')}</p>
<Code title="Caddyfile" text={snippet} />

<style>
	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}
</style>
