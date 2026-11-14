import { absUrl, AUTHOR, AUTHOR_URL, DESCRIPTION, LICENSE_URL, NAME, REPO_URL, SITE_ROOT } from './site';

/** schema.org SoftwareApplication za naslovnicu. */
export const softwareApplication = {
	'@context': 'https://schema.org',
	'@type': 'SoftwareApplication',
	name: NAME,
	description: DESCRIPTION,
	url: SITE_ROOT,
	applicationCategory: 'DeveloperApplication',
	operatingSystem: 'Linux',
	license: LICENSE_URL,
	codeRepository: REPO_URL,
	offers: { '@type': 'Offer', price: '0', priceCurrency: 'USD' },
	author: { '@type': 'Person', name: AUTHOR, url: AUTHOR_URL },
};

const SECTIONS: Record<string, string> = { docs: 'Docs', examples: 'Examples', reference: 'Reference' };

/** schema.org BreadcrumbList (Home > odjeljak > stranica) za stranice pod docs/examples/reference; inače undefined. */
export function breadcrumbList(id: string, title: string) {
	const [section, ...rest] = id.split('/');
	const sectionName = SECTIONS[section];
	if (!sectionName) return undefined;
	const crumbs = [
		{ name: 'Home', item: SITE_ROOT },
		{ name: sectionName, item: absUrl(`${section}/`) },
	];
	if (rest.length && rest.join('/') !== 'index') crumbs.push({ name: title, item: absUrl(`${id}/`) });
	return {
		'@context': 'https://schema.org',
		'@type': 'BreadcrumbList',
		itemListElement: crumbs.map((c, i) => ({ '@type': 'ListItem', position: i + 1, ...c })),
	};
}
