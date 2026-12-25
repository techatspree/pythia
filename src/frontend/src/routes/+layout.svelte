<script lang="ts">
	import '../app.css';
	import { onMount } from 'svelte';
	import { _ } from 'svelte-i18n';
	import logo from '#lib/assets/logo.svg';
	import RequireAuth from '#lib/auth/RequireAuth.svelte';
	import AppHeader from '#lib/components/AppHeader.svelte';
	import AppFooter from '#lib/components/AppFooter.svelte';
	import ErrorBanner from '#lib/components/ErrorBanner.svelte';
	import ConnectionLostDialog from '#lib/components/ConnectionLostDialog.svelte';
	import { connection } from '#lib/stores/connection.svelte.ts';
	import { getAuthProvider } from '#lib/auth/index.ts';
	import type { AuthAccount } from '#lib/auth/AuthProvider.ts';
	import { setUserLanguage } from '#lib/i18n/index.ts';
	import { SupportedLanguage } from '#lib/domain/domain.mjs';
	import { system } from '#lib/stores/system.svelte.ts';
	import { log } from '#lib/log.ts';

	let { children, data } = $props();

	// Runtime-config failure (task-162). getAuthProvider() reads the config, so
	// it must NOT be called when the config failed to load — this runs at script
	// top level, before any markup.
	// $derived, not a plain const: reading a $props() value at script top level
	// captures only its initial value (Svelte's state_referenced_locally warning),
	// and this file's own rule is to never copy a prop into local state.
	const configError = $derived<string | null>(data?.configError ?? null);
	const provider = $derived(configError === null ? getAuthProvider() : null);
	let account = $state<AuthAccount | null>(null);
	let ready = $state(false);
	let initError = $state<string | null>(null);

	// Initialise the active locale from the user's persisted preference once the
	// account resolves (task-125). Maps the ISO code to the domain enum; falls
	// back to DE (dev accounts carry no backend language).
	//
	// Awaited BEFORE `account` is set (task-228): the account renders components
	// that load data, and a store resolves its error text once, through get(_).
	// A failure before the catalog is active would stay in the previous language.
	async function applyAccountLanguage(acc: AuthAccount | null) {
		const code = acc?.language ?? 'de';
		const lang = SupportedLanguage.values().find((v) => v.code === code) ?? SupportedLanguage.DE;
		await setUserLanguage(lang);
	}

	async function refresh() {
		if (provider === null) return;
		const loaded = await provider.loadAccount();
		await applyAccountLanguage(loaded);
		account = loaded;
	}

	onMount(async () => {
		if (provider === null) {
			ready = true;
			return;
		}
		// The installation's name (task-146). Unauthenticated and deliberately
		// NOT awaited into the auth path: it must not gate rendering, and the
		// login screen needs it before an account exists. Its own catch logs and
		// leaves the built-in name in place.
		void system.load();
		try {
			// Entra/MSAL must be initialized before reading the account (init()
			// also processes the post-login redirect); the dev module's init() is
			// a no-op. loadAccount() then resolves the authoritative account —
			// for Entra from GET /api/auth/me (roles from the backend), for dev
			// client-side. Runs client-side only (ssr is disabled for this layout).
			await provider.init();
			const loaded = await provider.loadAccount();
			await applyAccountLanguage(loaded);
			account = loaded;
		} catch (e) {
			log.error('loadAccount failed:', e);
			const message = e instanceof Error ? e.message : String(e);
			initError = $_('apiError.startupFailed', { values: { message } });
		} finally {
			ready = true;
		}
	});
</script>

<svelte:head>
	<link rel="icon" type="image/svg+xml" href={logo} />
	<link rel="alternate icon" href="/favicon-32.png" />
	<link rel="shortcut icon" href="/favicon.ico" />
	<link rel="apple-touch-icon" href="/apple-touch-icon.png" />
	<link rel="manifest" href="/site.webmanifest" />
	<!-- The installation's optional stylesheet (task-146), LAST so it overrides
	     app.css. Delivered as a <link> rather than injected <style> text: a
	     `</style>` sequence in an uploaded file would close the element early.
	     Rendered ONLY when one is configured — an unconditional link would 404
	     on every page of a default install, and a 404 subresource logs a console
	     error that `e2e/smoke.test.ts` (rightly) fails on. -->
	{#if system.settings?.hasCustomCss}
		<link rel="stylesheet" href="/api/system/css" />
	{/if}
</svelte:head>

<!-- A column at least one screen tall, so the footer (task-210) sits at the
     bottom of a short page and after the content of a long one. -->
<div class="min-h-screen flex flex-col">
<AppHeader {account} onlogout={refresh} />

<!-- `main` is deliberately a plain block: making it a flex container turns every
     page's root element into a flex item, whose automatic minimum size stops the
     TreeTable's horizontal scroll wrapper from overflowing (caught by
     `e2e/treetable-responsive.test.ts`). A route that paints its own background
     therefore ends it with its content rather than at the fold. It IS a flex
     ITEM of the column above (`flex-1` pushes the footer down); `min-w-0` keeps
     that from imposing an automatic minimum width on the same scroll wrapper. -->
<main class="flex-1 min-w-0">
	{#if configError}
		<!-- The message arrives ALREADY TRANSLATED: runtimeConfig.ts resolves it
		     through get(_) before throwing, because +layout.ts awaits waitLocale()
		     first. Rendering it here rather than letting the load throw is what
		     keeps it visible at all. -->
		<div class="p-6">
			<ErrorBanner message={configError} />
		</div>
	{:else if initError}
		<div class="p-6">
			<ErrorBanner message={initError} ondismiss={() => (initError = null)} />
		</div>
	{:else if ready}
		<RequireAuth {account} {refresh} {children} />
	{:else}
		<p class="p-6 text-sm text-ink-muted">Loading…</p>
	{/if}
</main>

<AppFooter {account} />
</div>

<!-- Global connection watchdog: overlays every route (session chrome included). -->
{#if connection.blocked}
	<ConnectionLostDialog />
{/if}
