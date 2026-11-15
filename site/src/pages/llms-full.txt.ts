// llms-full.txt: sve upute u jednoj datoteci (scripts/llms.mjs).
import { llmsFullTxt, loadGuides } from '../../scripts/llms.mjs';

export const GET = () =>
	new Response(llmsFullTxt(loadGuides(process.cwd())), { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
