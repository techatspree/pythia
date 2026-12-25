import { test, expect, type Page } from '@playwright/test';
import { catalogText } from './helpers';
import {
	ErrorBanner,
	UndoConflictDialog,
	UndoHistoryPanel,
	UndoToolbar,
	VersionEditorPage
} from './pages';

const API = 'http://localhost:8090';

// The API endpoints are role-protected (task-091); authenticate the raw
// request context as dev-admin. UI navigations already run as dev-admin via
// the global storageState.
test.use({ extraHTTPHeaders: { Authorization: 'Dev dev-admin' } });

async function createProject(page: Page): Promise<string> {
	const res = await page.request.post(`${API}/api/projects`, {
		data: { name: 'Undo Project', description: 'e2e undo', client: 'Tester' }
	});
	expect(res.status(), `POST /api/projects failed: ${await res.text()}`).toBe(201);
	return (await res.json()).id;
}

async function createEstimation(page: Page, projectId: string): Promise<string> {
	const res = await page.request.post(`${API}/api/projects/${projectId}/estimations`, {
		data: { offer: 'UNDO-001', description: 'undo estimation' }
	});
	expect(res.status(), `POST estimations failed: ${await res.text()}`).toBe(201);
	return (await res.json()).id;
}

async function createDraft(page: Page, estimationId: string): Promise<number> {
	const res = await page.request.post(`${API}/api/estimations/${estimationId}/versions`);
	expect(res.status(), `POST versions failed: ${await res.text()}`).toBe(201);
	return (await res.json()).versionNumber;
}

async function populateDraft(page: Page, estimationId: string) {
	const res = await page.request.put(`${API}/api/estimations/${estimationId}/versions/draft`, {
		data: {
			dailyRate: 900,
			stdDevFactor: 2,
			roots: [
				{
					type: 'GROUP',
					title: 'Development',
					children: [
						{ type: 'FIXED', description: 'Feature A', minEffort: 2, expectedEffort: 4, maxEffort: 6 }
					]
				}
			]
		}
	});
	expect(res.status(), `PUT draft failed: ${await res.text()}`).toBe(200);
}

/** Mocks an HTTP 500 and returns the complete translated sentence it must show. */
async function mockFailure(
	page: Page,
	kind: 'undo' | 'redo',
	key: 'history.undoFailed' | 'history.redoFailed'
): Promise<string> {
	await page.route(`**/api/estimations/*/versions/draft/${kind}`, (route) =>
		route.fulfill({
			status: 500,
			contentType: 'application/json',
			body: JSON.stringify({ message: 'Internal English detail', status: 500 })
		})
	);
	const reason = catalogText('apiError.requestFailed').replace('{status}', '500');
	return catalogText(key).replace('{message}', reason);
}

test('undo/redo revert and re-apply a grid edit via keyboard', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	await page.goto(`/estimations/${estimationId}/versions/${versionNumber}?draft=true`);
	await page.waitForLoadState('networkidle');

	// Optimistic cell of the first leaf (group 0 › child 0, column 1).
	const cellSelector = '[data-cell="0-0-1"]';
	await expect(page.locator(cellSelector)).toHaveValue('2');

	// Edit it and let the autosave PUT (+ history refresh) record the mutation.
	await page.locator(cellSelector).fill('9');
	await page.waitForTimeout(1500); // debounce (800ms) + PUT + history refresh
	await page.waitForLoadState('networkidle');
	await expect(page.locator(cellSelector)).toHaveValue('9');

	// Ctrl+Z reverts to the pre-edit value.
	const undoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/undo') && r.request().method() === 'POST'
	);
	await page.keyboard.press('Control+z');
	await undoResp;
	await expect(page.locator(cellSelector)).toHaveValue('2');

	// Ctrl+Shift+Z re-applies the edit.
	const redoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/redo') && r.request().method() === 'POST'
	);
	await page.keyboard.press('Control+Shift+z');
	await redoResp;
	await expect(page.locator(cellSelector)).toHaveValue('9');
});

test('undo/redo revert and re-apply via toolbar buttons', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	const editor = new VersionEditorPage(page);
	const toolbar = new UndoToolbar(page);

	await editor.gotoDraft(estimationId, versionNumber);

	const cell = editor.cell('0-0-1');
	await expect(cell).toHaveValue('2');

	await cell.fill('9');
	await page.waitForTimeout(1500); // debounce + PUT + history refresh
	await page.waitForLoadState('networkidle');
	await expect(cell).toHaveValue('9');

	await expect(toolbar.undoButton).toBeEnabled();
	const undoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/undo') && r.request().method() === 'POST'
	);
	await toolbar.undo();
	await undoResp;
	await expect(cell).toHaveValue('2');

	await expect(toolbar.redoButton).toBeEnabled();
	const redoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/redo') && r.request().method() === 'POST'
	);
	await toolbar.redo();
	await redoResp;
	await expect(cell).toHaveValue('9');
});

test('Verlauf button toggles the history section under the toolbar', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	const editor = new VersionEditorPage(page);
	const toolbar = new UndoToolbar(page);
	const historyPanel = new UndoHistoryPanel(page);

	await editor.gotoDraft(estimationId, versionNumber);

	// Record a mutation so the panel has a row.
	await editor.cell('0-0-1').fill('9');
	await page.waitForTimeout(1500);
	await page.waitForLoadState('networkidle');

	await toolbar.expectHistoryPressed(false);

	await toolbar.toggleHistory();

	// The button reflects the open state, and the panel is already in view —
	// it renders directly under the toolbar (task-109), so NO scrolling is
	// involved. Do not add a scroll here: that would let the old
	// scroll-into-view workaround be reintroduced without failing this test.
	await toolbar.expectHistoryPressed(true);
	await historyPanel.expectTitleInViewport();
	// Page-global `ul li` on purpose: AppHeader's nav is deliberately NOT a
	// <ul>/<li> list and this count is what guards that (see
	// src/frontend/CLAUDE.md). Do not narrow it to the panel's own rows.
	await expect(page.locator('ul li')).not.toHaveCount(0);

	// Toggling off hides it again.
	await toolbar.toggleHistory();
	await toolbar.expectHistoryPressed(false);
	await expect(page.locator('ul li')).toHaveCount(0);
});

test('undo conflict opens the dialog; reload adopts the other user value', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	const editor = new VersionEditorPage(page);
	const toolbar = new UndoToolbar(page);
	const conflictDialog = new UndoConflictDialog(page);

	await editor.gotoDraft(estimationId, versionNumber);

	const cell = editor.cell('0-0-1');
	await expect(cell).toHaveValue('2');

	// dev-admin (the UI) edits → records a mutation attributed to dev-admin.
	await cell.fill('9');
	await page.waitForTimeout(1500);
	await page.waitForLoadState('networkidle');

	// A SECOND user (dev-estimator) changes the same draft on top.
	const put = await page.request.put(`${API}/api/estimations/${estimationId}/versions/draft`, {
		headers: { Authorization: 'Dev dev-estimator' },
		data: {
			dailyRate: 900,
			stdDevFactor: 2,
			roots: [
				{
					type: 'GROUP',
					title: 'Development',
					children: [
						{ type: 'FIXED', description: 'Feature A', minEffort: 5, expectedEffort: 4, maxEffort: 6 }
					]
				}
			]
		}
	});
	expect(put.status(), `second-user PUT failed: ${await put.text()}`).toBe(200);

	// dev-admin attempts undo → backend 409 → conflict dialog appears.
	const undoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/undo') && r.request().method() === 'POST'
	);
	await toolbar.undo();
	expect((await undoResp).status()).toBe(409);

	await conflictDialog.expectVisible();
	// 'Dev Estimator' is the blocking fixture user's display name — data.
	await expect(conflictDialog.dialog).toContainText('Dev Estimator');

	// Reloading closes the dialog and adopts the other user's value 5.
	await conflictDialog.reload();
	await conflictDialog.expectHidden();
	await expect(cell).toHaveValue('5');
});

test('a failed undo (HTTP 500) shows the translated message and keeps the edit', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	const editor = new VersionEditorPage(page);
	const toolbar = new UndoToolbar(page);

	await editor.gotoDraft(estimationId, versionNumber);

	const cell = editor.cell('0-0-1');
	await expect(cell).toHaveValue('2');

	await cell.fill('9');
	await page.waitForTimeout(1500); // debounce + PUT + history refresh
	await page.waitForLoadState('networkidle');
	await expect(cell).toHaveValue('9');

	await expect(toolbar.undoButton).toBeEnabled();
	const message = await mockFailure(page, 'undo', 'history.undoFailed');
	await toolbar.undo();

	await new ErrorBanner(page).expectMessage(message);
	await expect(cell).toHaveValue('9');
	await expect(toolbar.undoButton).toBeEnabled();
});

test('a failed redo (HTTP 500) shows the translated message and keeps the value', async ({ page }) => {
	const projectId = await createProject(page);
	const estimationId = await createEstimation(page, projectId);
	const versionNumber = await createDraft(page, estimationId);
	await populateDraft(page, estimationId);

	const editor = new VersionEditorPage(page);
	const toolbar = new UndoToolbar(page);

	await editor.gotoDraft(estimationId, versionNumber);

	const cell = editor.cell('0-0-1');
	await expect(cell).toHaveValue('2');

	await cell.fill('9');
	await page.waitForTimeout(1500); // debounce + PUT + history refresh
	await page.waitForLoadState('networkidle');
	await expect(cell).toHaveValue('9');

	await expect(toolbar.undoButton).toBeEnabled();
	const undoResp = page.waitForResponse(
		(r) => r.url().includes('/versions/draft/undo') && r.request().method() === 'POST'
	);
	await toolbar.undo();
	await undoResp;
	await expect(cell).toHaveValue('2');
	await expect(toolbar.redoButton).toBeEnabled();

	const message = await mockFailure(page, 'redo', 'history.redoFailed');
	await toolbar.redo();

	await new ErrorBanner(page).expectMessage(message);
	await expect(cell).toHaveValue('2');
	await expect(toolbar.redoButton).toBeEnabled();
});
