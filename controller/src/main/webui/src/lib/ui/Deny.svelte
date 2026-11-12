<script lang="ts">
	import { t } from '../i18n/t';

	/**
	 * Napomena na mjestu okvira ili gumba koji korisnik bez prava ne vidi (mockup `deny`). Skrivanje je samo za
	 * udobnost; kontroler isto pravo provjerava na svakom endpointu.
	 */
	interface Props {
		/** pravo (npr. `svc.delete`) ili ključ opisa ispod `pravo.opis` (npr. `postavke`) */
		perm: string;
	}

	let { perm }: Props = $props();
</script>

<div class="note deny" data-perm={perm}>{t('pravo.nemas', { opis: t(`pravo.opis.${perm}`) })}</div>

<style>
	.deny {
		margin: 6px 0;
	}
</style>
