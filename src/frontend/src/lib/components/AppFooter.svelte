<script lang="ts">
	import { _ } from 'svelte-i18n';
	import OssNoticesDialog from '#lib/components/OssNoticesDialog.svelte';
	import ErrorBanner from '#lib/components/ErrorBanner.svelte';
	import { applicationVersion } from '#lib/stores/version.svelte.ts';
	import type { AuthAccount } from '#lib/auth/AuthProvider.ts';

	// The ONE app footer, the counterpart to AppHeader: rendered by the root
	// layout on every route. It holds the legal information, deliberately kept
	// out of the header so it does not compete with navigation (task-210 moved
	// the licences link here from the user menu). Add further legal links (an
	// imprint, a privacy notice) to the row below rather than to the header.
	// Like the header's navigation, the links show only to a signed-in user.
	// On the left it shows the running backend's version (task-227), which
	// GET /api/system/version serves to signed-in users only.
	let { account }: { account: AuthAccount | null } = $props();

	let ossNoticesOpen = $state(false);

	$effect(() => {
		if (account) void applicationVersion.load();
	});
</script>

{#if account}
	<footer class="border-t border-hairline bg-white" data-testid="app-footer">
		<ErrorBanner
			message={applicationVersion.error}
			ondismiss={() => (applicationVersion.error = null)}
		/>
		<div class="px-6 py-2 flex flex-wrap items-center justify-between gap-4 text-xs">
			{#if applicationVersion.version}
				<span data-testid="app-footer.version" class="text-ink-faint"
					>{$_('footer.version', { values: { version: applicationVersion.version } })}</span
				>
			{/if}
			<button
				type="button"
				data-testid="app-footer.oss-notices"
				class="ml-auto text-ink-muted hover:text-ink-strong underline-offset-2 hover:underline"
				onclick={() => (ossNoticesOpen = true)}
			>{$_('footer.ossNotices')}</button>
		</div>
	</footer>

	<OssNoticesDialog bind:open={ossNoticesOpen} />
{/if}
