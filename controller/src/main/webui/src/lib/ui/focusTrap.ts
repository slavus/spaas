const FOCUSABLE =
	'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

/**
 * Modalni dijalog: pri otvaranju fokus ide na element s `data-autofocus` (inače na prvi fokusabilni), Tab i
 * Shift+Tab kruže unutar dijaloga, a pri zatvaranju fokus se vraća na element koji je bio fokusiran prije otvaranja.
 */
export function focusTrap(node: HTMLElement): { destroy: () => void } {
	const before = document.activeElement as HTMLElement | null;
	const items = () => [...node.querySelectorAll<HTMLElement>(FOCUSABLE)];
	queueMicrotask(() => {
		const first = node.querySelector<HTMLElement>('[data-autofocus]') ?? items()[0];
		first?.focus();
	});
	function onkeydown(e: KeyboardEvent) {
		if (e.key !== 'Tab') return;
		const list = items();
		if (!list.length) return;
		const first = list[0];
		const last = list[list.length - 1];
		if (e.shiftKey && (document.activeElement === first || !node.contains(document.activeElement))) {
			e.preventDefault();
			last.focus();
		} else if (!e.shiftKey && (document.activeElement === last || !node.contains(document.activeElement))) {
			e.preventDefault();
			first.focus();
		}
	}
	node.addEventListener('keydown', onkeydown);
	return {
		destroy() {
			node.removeEventListener('keydown', onkeydown);
			if (before && document.contains(before)) before.focus();
		}
	};
}
