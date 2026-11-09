/**
 * Premješta element u `document.body` (dijalozi i potvrde): unutar kartice ili panela `.sh` element je u njihovom
 * kontekstu slaganja (z-index), pa bi ga kartice prekrile.
 */
export function portal(node: HTMLElement): { destroy: () => void } {
	document.body.appendChild(node);
	return {
		destroy() {
			node.remove();
		}
	};
}
