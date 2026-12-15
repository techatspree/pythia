import { test, expect, request as playwrightRequest } from '@playwright/test';
import { loginAsDev } from './helpers';
import { AppFooter, ProjectsListPage } from './pages';

// The running application's version in the footer (task-227). The expected
// value is whatever the backend reports, never a hardcoded version: it changes
// with every release.
const API = 'http://localhost:8090';

async function versionFromApi(): Promise<string> {
	const ctx = await playwrightRequest.newContext({
		baseURL: API,
		extraHTTPHeaders: { Authorization: 'Dev dev-viewer' }
	});
	const res = await ctx.get('/api/system/version');
	expect(res.status()).toBe(200);
	const { version } = (await res.json()) as { version: string };
	await ctx.dispose();
	return version;
}

test('the footer shows the version the backend reports', async ({ page }) => {
	const version = await versionFromApi();
	await loginAsDev(page, 'dev-viewer');
	await new ProjectsListPage(page).goto();
	const footer = new AppFooter(page);
	await footer.expectVisible();
	await footer.expectVersion(version);
});

test('a failed version load shows a banner in the footer and no version', async ({ page }) => {
	// A 500, not 502/503/504: those would trigger the connection-lost dialog
	// (src/lib/api/fetch.ts). Installed before navigation, so the first load fails.
	await page.route('**/api/system/version', (r) =>
		r.fulfill({ status: 500, contentType: 'application/json', body: '{}' })
	);
	await loginAsDev(page, 'dev-viewer');
	await new ProjectsListPage(page).goto();
	const footer = new AppFooter(page);
	await footer.expectVisible();
	await footer.expectVersionError();
	await footer.expectVersionAbsent();
});

test('GET /api/system/version without Authorization is 401', async () => {
	const ctx = await playwrightRequest.newContext({ baseURL: API });
	const res = await ctx.get('/api/system/version');
	expect(res.status()).toBe(401);
	await ctx.dispose();
});
