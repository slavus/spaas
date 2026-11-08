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

export function short(commit: string | null | undefined): string {
	return commit ? commit.slice(0, 7) : '';
}
