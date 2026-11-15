// Markdown kopija svake upute za LLM agente: /spaas/docs/guide/<slug>.md (scripts/llms.mjs).
import type { APIRoute } from 'astro';
import { loadGuides } from '../../../../scripts/llms.mjs';

export function getStaticPaths() {
	return loadGuides(process.cwd()).map((g) => ({ params: { slug: g.slug }, props: { markdown: g.markdown } }));
}

export const GET: APIRoute = ({ props }) =>
	new Response(props.markdown, { headers: { 'Content-Type': 'text/markdown; charset=utf-8' } });
