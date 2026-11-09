<script lang="ts">
	import { api, type DnsCheck } from '../api';
	import { t } from '../i18n/t';

	/**
	 * Upozorenje (ne blokira spremanje) kad A/AAAA zapisi domene ne pokazuju na edge node: Caddy tada ne može dobiti
	 * certifikat. Provjera kreće nakon kratke stanke u tipkanju; neuspjeli poziv ne prikazuje ništa.
	 */
	interface Props {
		domain: string | null;
		/** ms čekanja nakon zadnje promjene */
		delay?: number;
	}

	let { domain, delay = 400 }: Props = $props();

	let result = $state<DnsCheck | null>(null);

	$effect(() => {
		const d = domain;
		result = null;
		if (!d) return;
		let cancelled = false;
		const timer = setTimeout(async () => {
			try {
				const r = await api.dnsCheck(d);
				if (!cancelled) result = r;
			} catch {
				// neispravna domena ili nedostupan kontroler: poruku daje spremanje
			}
		}, delay);
		return () => {
			cancelled = true;
			clearTimeout(timer);
		};
	});
</script>

{#if result && result.pointsToEdge === false}
	<div class="note" role="note">
		{t('dns.upozorenje', {
			domena: result.domain,
			edge: result.edgeAddresses.length > 0 ? result.edgeAddresses.join(', ') : t('dns.edgeNepoznat')
		})}
		{#if result.error}<small class="mu">{result.error}</small>{:else if result.addresses.length > 0}<small class="mu"
				>{t('dns.sada', { adrese: result.addresses.join(', ') })}</small
			>{/if}
	</div>
{/if}

<style>
	small {
		display: block;
		margin-top: 4px;
	}
</style>
