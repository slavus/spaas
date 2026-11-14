import { AUTHOR, AUTHOR_URL, DESCRIPTION, LICENSE_URL, NAME, REPO_URL, SITE_ROOT } from './site';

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
