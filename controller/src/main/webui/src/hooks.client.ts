import type { HandleClientError } from '@sveltejs/kit/hooks';
import { errorInfo } from '#lib/errorInfo.ts';

/**
 * Neočekivane greške u pregledniku (učitavanje modula, kod stranice, poziv kontrolera) idu na +error.svelte s
 * uzrokom. Greške frameworka (npr. 404) zadržavaju svoju poruku.
 */
export const handleError: HandleClientError = ({ kind, error }) => {
	console.error('[spaas] greška stranice', kind, error);
	if (kind === 'framework') {
		return { message: error.message, kind: error.status === 404 ? 'nema' : 'kod' };
	}
	if (kind === 'app') {
		return error;
	}
	return errorInfo(error, 'Internal Error');
};
