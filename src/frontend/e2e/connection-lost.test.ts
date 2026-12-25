import { test, expect } from '@playwright/test';
import { catalogText } from './helpers';
import { ConnectionLostDialog } from './pages';

const LOCAL = 'http://localhost:5173';

// Connection watchdog (task-136): a genuine backend connection loss blocks the
// whole app with a modal that only clears after a heartbeat + acknowledge.
function seed(subject: string) {
	return {
		cookies: [],
		origins: [{ origin: LOCAL, localStorage: [{ name: 'devAuthSubject', value: subject }] }]
	};
}

test('connection loss blocks the app until the backend returns and the user acknowledges', async ({
	browser
}) => {
	const ctx = await browser.newContext({
		baseURL: LOCAL,
		storageState: seed('dev-admin')
	});
	const page = await ctx.newPage();
	const lost = new ConnectionLostDialog(page);
	// Match ONLY root-level backend calls (`//host/api/…`), not Vite source
	// modules like `/src/lib/api/fetch.ts` — a `**/api/**` glob would abort those
	// too and break the app's own JS loading.
	const backendApi = /https?:\/\/[^/]+\/api\//;
	try {
		await page.goto('/projects');
		await expect(page.getByTestId('brand-logo')).toBeVisible();
		// The user's language is applied (it comes from GET /api/auth/me).
		const sessionsLink = page.getByTestId('nav-sessions');
		await expect(sessionsLink).toHaveText(catalogText('nav.sessions'));

		// Simulate backend loss: abort every backend /api call (the heartbeat too).
		await page.route(backendApi, (r) => r.abort());

		// In-app navigation loads the sessions list via apiFetch → aborted → the
		// watchdog blocks the app. Not a reload: that could not read the user's
		// language either, and the dialog would fall back to German.
		await sessionsLink.click();
		await expect(lost.dialog).toBeVisible();
		await expect(lost.cause).toHaveText(catalogText('connection.cause.unreachable'));
		await expect(lost.acknowledgeButton).toBeDisabled();

		// Backend returns: stop aborting; the ~3s heartbeat re-enables acknowledge.
		await page.unroute(backendApi);
		await expect(lost.acknowledgeButton).toBeEnabled({ timeout: 8000 });

		// Acknowledge → full reload → the block is gone.
		await lost.acknowledge();
		await expect(lost.dialog).toHaveCount(0);
	} finally {
		await ctx.close();
	}
});
