// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';

afterEach(() => {
  cleanup();
  document.head.querySelector('meta[name="referrer"]')?.remove();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
});

async function openLanding(href: string) {
  vi.resetModules();
  const request = vi
    .fn<typeof fetch>()
    .mockResolvedValue(new Response(null, { status: 204 }));
  vi.stubGlobal('fetch', request);
  window.history.replaceState(null, '', href);
  const { default: App } = await import('./App');
  render(<App />);
  return request;
}

it('mounts the verification link without sending anything until the user submits', async () => {
  const request = await openLanding(
    '/verify-email?ignored=1#token=synthetic-verification'
  );
  screen.getByRole('heading', { name: 'Verify your email' });
  expect(window.location.search + window.location.hash).toBe('');
  expect(request).not.toHaveBeenCalled();

  fireEvent.click(screen.getByRole('button', { name: 'Verify email' }));
  expect((await screen.findByRole('status')).textContent).toContain(
    'Your email address is verified.'
  );
  expect(request).toHaveBeenCalledExactlyOnceWith(
    '/api/account/auth/verify-email',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: 'synthetic-verification' }),
    }
  );
});

it('mounts the reset form and sends the typed password only on explicit submission', async () => {
  const request = await openLanding('/reset-password#token=synthetic-reset');
  screen.getByRole('heading', { name: 'Choose a new password' });
  const input = screen.getByLabelText('New password');
  expect(window.location.hash).toBe('');
  expect(request).not.toHaveBeenCalled();
  fireEvent.change(input, { target: { value: 'test-password' } });
  expect(request).not.toHaveBeenCalled();

  fireEvent.click(screen.getByRole('button', { name: 'Update password' }));
  expect((await screen.findByRole('status')).textContent).toContain(
    'Your password has been updated.'
  );
  expect(request).toHaveBeenCalledExactlyOnceWith(
    '/api/account/auth/complete-password-reset',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        token: 'synthetic-reset',
        newPassword: 'test-password',
      }),
    }
  );
});

it('captures replacement reset links in the same document and resets the form', async () => {
  const request = await openLanding('/reset-password');
  screen.getByText(/this link is invalid/i);

  window.location.hash = 'token=00000000-0000-4000-8000-000000000001';
  const firstInput =
    await screen.findByLabelText<HTMLInputElement>('New password');
  expect(window.location.hash).toBe('');
  fireEvent.change(firstInput, { target: { value: 'unsent-password' } });

  window.location.hash = 'token=00000000-0000-4000-8000-000000000002';
  const secondInput = await screen.findByDisplayValue<HTMLInputElement>('');
  expect(secondInput).not.toBe(firstInput);
  expect(window.location.hash).toBe('');
  expect(request).not.toHaveBeenCalled();

  fireEvent.change(secondInput, { target: { value: 'test-password' } });
  fireEvent.click(screen.getByRole('button', { name: 'Update password' }));
  await screen.findByText('Your password has been updated.');
  expect(request).toHaveBeenCalledExactlyOnceWith(
    '/api/account/auth/complete-password-reset',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        token: '00000000-0000-4000-8000-000000000002',
        newPassword: 'test-password',
      }),
    }
  );
});

it('does not retain reset form state after Back to a tokenless entry', async () => {
  const request = await openLanding('/reset-password');
  screen.getByText(/this link is invalid/i);

  // Apply the destination then deliver the browser's ordered events
  // synchronously, without loading a page or relying on traversal timers.
  window.history.pushState(null, '', '/reset-password#token=synthetic-next');
  fireEvent(window, new PopStateEvent('popstate'));
  const firstInput = screen.getByLabelText<HTMLInputElement>('New password');
  expect(window.location.hash).toBe('');
  fireEvent.change(firstInput, { target: { value: 'unsent-password' } });
  fireEvent(window, new HashChangeEvent('hashchange'));
  expect(screen.getByLabelText('New password')).toBe(firstInput);
  expect(firstInput.value).toBe('unsent-password');

  window.history.replaceState(null, '', '/reset-password');
  fireEvent(window, new PopStateEvent('popstate'));
  fireEvent(window, new HashChangeEvent('hashchange'));
  screen.getByText(/this link is invalid/i);
  expect(screen.queryByLabelText('New password')).toBeNull();
  expect(request).not.toHaveBeenCalled();
});
