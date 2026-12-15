import type { Locator, Page } from '@playwright/test';
import { expect } from '@playwright/test';
import { catalogText } from '../helpers';

/** The app footer with the legal links (task-210), on every route for a signed-in user. */
export class AppFooter {
	constructor(private readonly page: Page) {}

	async expectVisible(): Promise<void> {
		await expect(this.page.getByRole('contentinfo')).toBeVisible();
		await expect(this.page.getByTestId('app-footer')).toBeVisible();
	}

	/** The running version (task-227), rendered through `footer.version`. */
	get version(): Locator {
		return this.page.getByTestId('app-footer').getByTestId('app-footer.version');
	}

	async expectVersion(version: string): Promise<void> {
		await expect(this.version).toHaveText(catalogText('footer.version').replace('{version}', version));
	}

	async expectVersionAbsent(): Promise<void> {
		await expect(this.version).toHaveCount(0);
	}

	/**
	 * The footer's own banner for a failed version load. Scoped to the footer,
	 * so a page banner shown at the same time cannot cause a strict-mode
	 * violation.
	 */
	async expectVersionError(): Promise<void> {
		await expect(
			this.page.getByTestId('app-footer').getByTestId('error-banner')
		).toContainText(catalogText('footer.versionLoadFailed'));
	}

	/** Opens the "Open-Source-Lizenzen" dialog; drive it with OssNoticesDialog. */
	async openOssNotices(): Promise<void> {
		await this.page.getByTestId('app-footer').getByTestId('app-footer.oss-notices').click();
	}
}
