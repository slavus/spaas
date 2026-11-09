// See https://svelte.dev/docs/kit/types#app.d.ts
// for information about these interfaces
declare global {
	namespace App {
		/** Greška koju prikazuje +error.svelte; puni je hooks.client.ts. */
		interface Error {
			message: string;
			/** modul | api | mreza | kod | nema */
			kind?: string;
			/** HTTP status odgovora kontrolera (za kind=api) */
			apiStatus?: number;
			/** tehnički detalj: poruka iznimke, prva linija stacka ili poruka kontrolera */
			detail?: string;
			/** oznaka greške u logu kontrolera (za 500 s kontrolera) */
			errorId?: string;
		}
		// interface Locals {}
		// interface PageData {}
		// interface PageState {}
		// interface Platform {}
	}
}

export {};
