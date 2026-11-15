// llms.txt (llmstxt.org): popis uputa s poveznicama na Markdown (scripts/llms.mjs).
import { llmsTxt, loadGuides } from '../../scripts/llms.mjs';

export const GET = () =>
	new Response(llmsTxt(loadGuides(process.cwd())), { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
