import { test, expect } from '@playwright/test';

test.describe('Production Gateway & Connectivity Verification', () => {
  test.afterEach(async ({ page }) => {
    try {
      await page.unrouteAll({ behavior: 'ignoreErrors' });
    } catch {}
  });

  test('1. Backend unreachable shows clear error screen without any demo fallback', async ({ page }) => {
    const abortHandler = (route: any) => route.abort('connectionrefused');
    await page.route('**/actuator/health', abortHandler);
    await page.route('**/api/**', abortHandler);
    await page.route('**/ws/**', abortHandler);

    await page.goto('http://localhost:5173');

    await expect(page.locator("text=Can't reach the Aegis server")).toBeVisible({ timeout: 15000 });
    await expect(page.getByRole('button', { name: /Retry connection/i })).toBeVisible();
    await expect(page.locator('button:has-text("Open demo mode")')).not.toBeVisible();
  });

  test('2. Public login page contains Citizen passwordless OTP + Emergency 112 + Staff link only (no role tabs)', async ({ page }) => {
    await page.goto('http://localhost:5173');

    await expect(page.locator('h1:has-text("Sign in or create account")')).toBeVisible({ timeout: 15000 });
    await expect(page.getByTestId('call-112-btn')).toBeVisible();
    await expect(page.getByTestId('guest-sos-trigger')).toBeVisible();
    await expect(page.getByTestId('staff-signin-link')).toBeVisible();

    // Verify client-selected role tabs and self-register tabs are permanently gone
    await expect(page.locator('#login-tab-dispatcher')).not.toBeVisible();
    await expect(page.locator('#login-tab-responder')).not.toBeVisible();
    await expect(page.locator('#login-tab-hospital')).not.toBeVisible();
    await expect(page.locator('a:has-text("Administrator sign in")')).not.toBeVisible();
  });
});
