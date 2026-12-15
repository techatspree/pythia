import { apiFetch } from '#lib/api/fetch.ts';
import { assertOk } from '#lib/api/errors.ts';
import type { components } from '#lib/api/schema.d.ts';
import { get } from 'svelte/store';
import { _ } from 'svelte-i18n';

// Thin typed wrappers over apiFetch for the per-installation system settings
// (task-146). The stylesheet itself is NOT fetched here — the root layout pulls
// it in with a plain <link rel="stylesheet" href="/api/system/css">, which is
// why that endpoint is @PermitAll on the backend.

export type SystemSettingsDto = components['schemas']['SystemSettingsDto'];
export type EffortDriverDto = components['schemas']['EffortDriverDto'];
export type ApplicationVersionDto = components['schemas']['ApplicationVersionDto'];

const BASE = '/api/system';

export async function getSystemSettings(): Promise<SystemSettingsDto> {
	const res = await apiFetch(BASE);
	await assertOk(res, 'Failed to load the system settings');
	return (await res.json()) as SystemSettingsDto;
}

/** The running application's version (task-227); signed-in users only. */
export async function getApplicationVersion(): Promise<ApplicationVersionDto> {
	const res = await apiFetch(`${BASE}/version`);
	await assertOk(res, get(_)('footer.versionLoadFailed'));
	return (await res.json()) as ApplicationVersionDto;
}

export async function updateSystemSettings(displayName: string | null): Promise<void> {
	const res = await apiFetch(BASE, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ displayName })
	});
	await assertOk(res, 'Failed to save the system settings');
}

/** Admin: switch the read-only MCP interface on or off (task-218). Its own endpoint, like hours-per-day. */
export async function updateMcpEnabled(enabled: boolean): Promise<void> {
	const res = await apiFetch(`${BASE}/mcp`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ enabled })
	});
	await assertOk(res, 'Failed to save the MCP setting');
}

/** Admin: hours of a working day (task-213). Its own endpoint — see the backend DTO. */
export async function updateHoursPerDay(hoursPerDay: number): Promise<void> {
	const res = await apiFetch(`${BASE}/hours-per-day`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ hoursPerDay })
	});
	await assertOk(res, 'Failed to save the hours per working day');
}

export async function getStandardDrivers(): Promise<EffortDriverDto[]> {
	const res = await apiFetch(`${BASE}/effort-drivers`);
	await assertOk(res, 'Failed to load the standard effort drivers');
	return (await res.json()) as EffortDriverDto[];
}

export async function replaceStandardDrivers(
	drivers: EffortDriverDto[]
): Promise<EffortDriverDto[]> {
	const res = await apiFetch(`${BASE}/effort-drivers`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify(drivers)
	});
	await assertOk(res, 'Failed to save the standard effort drivers');
	return (await res.json()) as EffortDriverDto[];
}

export async function uploadSystemCss(file: File): Promise<void> {
	const form = new FormData();
	form.append('file', file);
	const res = await apiFetch(`${BASE}/css`, { method: 'PUT', body: form });
	await assertOk(res, 'Failed to upload the stylesheet');
}

export async function deleteSystemCss(): Promise<void> {
	const res = await apiFetch(`${BASE}/css`, { method: 'DELETE' });
	await assertOk(res, 'Failed to remove the stylesheet');
}
