const dateTime = new Intl.DateTimeFormat('hr-HR', {
	day: 'numeric',
	month: 'numeric',
	year: 'numeric',
	hour: '2-digit',
	minute: '2-digit'
});

/** Datum i vrijeme u hrvatskom zapisu; neispravan ulaz vraća se nepromijenjen. */
export function when(iso: string | null | undefined): string {
	if (!iso) return '';
	const d = new Date(iso);
	return Number.isNaN(d.getTime()) ? iso : dateTime.format(d);
}

const dateOnly = new Intl.DateTimeFormat('hr-HR', { day: 'numeric', month: 'numeric', year: 'numeric' });

/**
 * Datum bez vremena u hrvatskom zapisu (npr. `keepUntil` iz `LocalDate`). `YYYY-MM-DD` se čita kao kalendarski dan,
 * bez pomaka vremenske zone; neispravan ulaz vraća se nepromijenjen.
 */
export function day(iso: string | null | undefined): string {
	if (!iso) return '';
	const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso);
	const d = m ? new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3])) : new Date(iso);
	return Number.isNaN(d.getTime()) ? iso : dateOnly.format(d);
}

export function short(commit: string | null | undefined): string {
	return commit ? commit.slice(0, 7) : '';
}
