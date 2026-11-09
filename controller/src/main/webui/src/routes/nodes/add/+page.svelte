<script lang="ts">
	import { t } from '#lib/i18n/t.ts';
	import NodeWizard from '#lib/nodes/NodeWizard.svelte';
</script>

<div class="ph">
	<div>
		<div class="crumb"><a class="u" href="/nodes">{t('noviNode.mrvice')}</a></div>
		<h1>{t('noviNode.naslov')}</h1>
	</div>
	<span class="sp"></span>
	<a class="u" href="/nodes">{t('noviNode.odustani')}</a>
</div>

<NodeWizard />
