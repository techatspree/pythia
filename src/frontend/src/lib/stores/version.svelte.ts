import { get } from 'svelte/store';
import { _ } from 'svelte-i18n';
import { getApplicationVersion } from '#lib/api/system.ts';
import { log } from '#lib/log.ts';

// The running application's version, shown in the footer (task-227). Loaded
// at most once, when the footer first shows for a signed-in account: the
// endpoint needs an account. Unlike the branding in system.svelte.ts, a
// failure is not swallowed: `error` drives an ErrorBanner in the footer.
class VersionStore {
	version = $state<string | null>(null);
	error = $state<string | null>(null);
	private loaded = false;

	async load(): Promise<void> {
		if (this.loaded) return;
		this.loaded = true;
		try {
			this.version = (await getApplicationVersion()).version;
		} catch (e: unknown) {
			log.error('application version: load failed', e);
			this.error = get(_)('footer.versionLoadFailed');
		}
	}
}

export const applicationVersion = new VersionStore();
