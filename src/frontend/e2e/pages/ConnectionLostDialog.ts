import type { Locator, Page } from '@playwright/test';

/** The blocking "connection lost" modal; the only `alertdialog` in the app. */
export class ConnectionLostDialog {
	constructor(private readonly page: Page) {}

	get dialog(): Locator {
		return this.page.getByRole('alertdialog');
	}

	get cause(): Locator {
		return this.page.getByTestId('connection-lost.cause');
	}

	/** Disabled until the heartbeat sees the backend again. */
	get acknowledgeButton(): Locator {
		return this.dialog.getByRole('button');
	}

	async acknowledge(): Promise<void> {
		await this.acknowledgeButton.click();
	}
}
