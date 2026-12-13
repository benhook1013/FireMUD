// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import App from '../App';
import {
  AccountControlUiApiError,
  type AccountControlUiApi,
} from '../api/accountControlUi';
import type { HostingStripe } from '../billing/hostingStripe';
import {
  createControlUiSessionStore,
  type ControlUiSessionStore,
} from './controlUiSession';

const origin = 'https://gateway.example.test';
const subscriptionId = '11111111-1111-4111-8111-111111111111';
const accountId = '22222222-2222-4222-8222-222222222222';
const checkoutPath = `/account/subscriptions/${subscriptionId}/checkout`;
const stores = new Set<ControlUiSessionStore>();

const firstInvoice = {
  subscriptionId,
  invoiceId: 'in_existing',
  paymentIntentId: 'pi_existing',
  paymentInstrumentId: '33333333-3333-4333-8333-333333333333',
  amount: '1299',
  currency: 'usd',
  tupleDigest: `sha256:${'a'.repeat(64)}`,
  expectedRowVersion: 3,
  state: 'AWAITING_PAYMENT',
  expiresAt: '2099-01-01T00:00:00Z',
  confirmationRequestId: null,
  preRowOriginalRequestId: null,
  authorizationVersion: 0,
};

function makeIds() {
  const ids = [
    '44444444-4444-4444-8444-444444444444',
    '55555555-5555-4555-8555-555555555555',
    '66666666-6666-4666-8666-666666666666',
    '77777777-7777-4777-8777-777777777777',
    '88888888-8888-4888-8888-888888888888',
  ];
  let index = 0;
  return () => ids[index++] ?? '99999999-9999-4999-8999-999999999999';
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

function setupApp(
  options: {
    key?: string;
    invoiceStatus?: number;
    loadStripeClient?: (publishableKey: string) => Promise<HostingStripe>;
  } = {}
) {
  const queries = new QueryClient({
    defaultOptions: {
      queries: { retry: false },
      mutations: { retry: false },
    },
  });
  const clearQueryCache = vi.fn(() => queries.clear());
  const fetchImpl = vi
    .fn<typeof fetch>()
    .mockImplementation(async (input, init) => {
      const url = input instanceof URL ? input : new URL(String(input));
      if (
        url.pathname ===
          `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice` &&
        (init?.method ?? 'GET') === 'GET'
      ) {
        if (options.invoiceStatus && options.invoiceStatus !== 200) {
          return new Response('private owner response', {
            status: options.invoiceStatus,
          });
        }
        return new Response(JSON.stringify(firstInvoice), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      return new Response('private owner response', { status: 404 });
    });
  const sessionStore = createControlUiSessionStore({
    origin: () => origin,
    fetchImpl,
    idFactory: makeIds(),
    clearQueryCache,
  });
  stores.add(sessionStore);
  const api: AccountControlUiApi = {
    login: vi.fn().mockResolvedValue({
      accountId,
      authToken: 'header.payload.signature',
      expiresAt: new Date(Date.now() + 60 * 60 * 1000).toISOString(),
    }),
  };
  const stripe: HostingStripe = {
    handleNextAction: vi.fn().mockResolvedValue({}),
  };
  const loadStripeClient =
    options.loadStripeClient ?? vi.fn().mockResolvedValue(stripe);
  window.history.replaceState({}, '', checkoutPath);
  const view = render(
    <QueryClientProvider client={queries}>
      <App
        accountCheckoutRouteProps={{
          sessionStore,
          api,
          stripePublishableKey: options.key ?? 'pk_test_firemud',
          loadStripeClient,
        }}
      />
    </QueryClientProvider>
  );
  return {
    ...view,
    api,
    queries,
    clearQueryCache,
    fetchImpl,
    sessionStore,
    loadStripeClient,
  };
}

async function signIn() {
  fireEvent.change(screen.getByLabelText('Account email'), {
    target: { value: 'owner@example.com' },
  });
  fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
    target: { value: 'primary-secret' },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
  await screen.findByText('in_existing');
}

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  for (const store of stores) store.signOut();
  stores.clear();
  window.history.replaceState({}, '', '/');
  vi.restoreAllMocks();
});

describe('App-owned first-invoice route', () => {
  it('labels the checkout tab and restores the previous title when leaving', async () => {
    const priorTitle = document.title;
    document.title = 'FireMUD';
    setupApp();
    try {
      expect(document.title).toBe('Hosting checkout | FireMUD');
      act(() => {
        window.history.replaceState({}, '', '/');
        window.dispatchEvent(new PopStateEvent('popstate'));
      });
      expect(document.title).toBe('FireMUD');
      act(() => {
        window.history.replaceState({}, '', checkoutPath);
        window.dispatchEvent(new PopStateEvent('popstate'));
      });
      expect(document.title).toBe('Hosting checkout | FireMUD');
    } finally {
      act(() => {
        window.history.replaceState({}, '', '/');
        window.dispatchEvent(new PopStateEvent('popstate'));
      });
      document.title = priorTitle;
    }
  });

  it('reads the latest pathname when navigation happens before listener registration', () => {
    window.history.replaceState({}, '', '/');
    const addListener = window.addEventListener.bind(window);
    vi.spyOn(window, 'addEventListener').mockImplementation(
      (type, listener, options) => {
        if (type === 'popstate') {
          window.history.replaceState({}, '', checkoutPath);
          window.dispatchEvent(new PopStateEvent('popstate'));
        }
        addListener(type, listener, options);
      }
    );

    render(<App />);

    expect(screen.getByText(/Account checkout requires HTTPS/)).toBeTruthy();
    expect(screen.queryByRole('heading', { name: 'Vite + React' })).toBeNull();
  });

  it('explains the HTTPS requirement before showing an ordinary HTTP login form', () => {
    expect(window.location.protocol).toBe('http:');
    window.history.replaceState({}, '', checkoutPath);
    const fetchImpl = vi.fn();
    vi.stubGlobal('fetch', fetchImpl);
    try {
      render(<App />);
      expect(screen.getByText(/Account checkout requires HTTPS/)).toBeTruthy();
      expect(screen.queryByRole('button', { name: 'Sign in' })).toBeNull();
      expect(fetchImpl).not.toHaveBeenCalled();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('renders the login form, loads only the existing owner invoice, and signs out locally', async () => {
    const { api, fetchImpl, clearQueryCache } = setupApp();
    expect(
      screen.getByRole('heading', { name: 'Sign in to Account' })
    ).toBeTruthy();
    expect(document.activeElement).not.toBe(
      screen.getByRole('heading', { name: 'Sign in to Account' })
    );
    const secretField = screen.getByLabelText('Primary authentication secret');
    const hintId = secretField.getAttribute('aria-describedby');
    expect(hintId && document.getElementById(hintId)?.textContent).toContain(
      'use WORLDS, then LOGIN <email>'
    );
    await signIn();
    expect(document.activeElement).toBe(
      screen.getByRole('heading', { name: 'Hosting checkout' })
    );

    expect(api.login).toHaveBeenCalledOnce();
    expect(fetchImpl).toHaveBeenCalledOnce();
    expect(fetchImpl.mock.calls[0][0]).toEqual(
      new URL(
        `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice`,
        origin
      )
    );
    expect(
      new Headers(fetchImpl.mock.calls[0][1]?.headers).get('authorization')
    ).toBe('Bearer header.payload.signature');
    expect(
      fetchImpl.mock.calls.some(([input]) =>
        String(input).includes('/first-invoice/confirm')
      )
    ).toBe(false);

    const signOut = screen.getByRole('button', { name: 'Sign out' });
    signOut.focus();
    fireEvent.click(signOut);
    const loginHeading = await screen.findByRole('heading', {
      name: 'Sign in to Account',
    });
    expect(document.activeElement).toBe(loginHeading);
    const email = screen.getByLabelText('Account email');
    email.focus();
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    expect(document.activeElement).toBe(email);
    expect(
      screen.getByText(/Account token revocation is not available here/)
    ).toBeTruthy();
    expect(clearQueryCache).toHaveBeenCalled();
    expect(
      fetchImpl.mock.calls.some(([input]) =>
        String(input).includes('/auth/logout')
      )
    ).toBe(false);
  });

  it('explains a naturally expired local session without implying payment cancellation', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'Date', 'performance'],
    });
    const { api, sessionStore } = setupApp();
    await act(async () => {
      await sessionStore.signIn(api, {
        email: 'owner@example.com',
        secret: 'fixture',
      });
    });
    expect(
      screen.getByRole('heading', { name: 'Hosting checkout' })
    ).toBeTruthy();
    await act(async () => vi.advanceTimersByTime(298_999));
    expect(
      screen.getByRole('heading', { name: 'Hosting checkout' })
    ).toBeTruthy();
    await act(async () => vi.advanceTimersByTime(1));
    expect(
      screen.getByText(
        'Your Account session expired. Sign in again to check Account status.'
      )
    ).toBeTruthy();
    expect(screen.getByRole('heading', { name: 'Sign in to Account' })).toBe(
      document.activeElement
    );
  });

  it('explains why a rejected Account session returns to sign-in', async () => {
    const { fetchImpl } = setupApp({ invoiceStatus: 401 });
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'fixture' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(
      'Account no longer accepts this session. Sign in again to check Account status.'
    );
    expect(
      screen.queryByText(/Account token revocation is not available here/)
    ).toBeNull();
    expect(screen.queryByText('private owner response')).toBeNull();
    expect(fetchImpl).toHaveBeenCalledOnce();
  });

  it('keeps Account status recovery available when the Vite key is missing', async () => {
    const loadStripeClient = vi.fn();
    const { fetchImpl } = setupApp({ key: '', loadStripeClient });
    await signIn();
    expect(screen.getByText(/publishable key is not configured/)).toBeTruthy();
    expect(loadStripeClient).not.toHaveBeenCalled();
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(2));
    expect(
      fetchImpl.mock.calls.every(
        ([, init]) => (init?.method ?? 'GET') === 'GET'
      )
    ).toBe(true);
  });

  it('reads and refreshes Account status while Stripe loading fails', async () => {
    const loadStripeClient = vi
      .fn()
      .mockRejectedValue(new Error('script blocked'));
    const { fetchImpl } = setupApp({ loadStripeClient });
    await signIn();
    await screen.findByText(
      'Stripe authentication is unavailable. Account status recovery remains available. Reload this page to retry loading Stripe.'
    );
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(2));
    expect(
      fetchImpl.mock.calls.every(
        ([, init]) => (init?.method ?? 'GET') === 'GET'
      )
    ).toBe(true);
  });

  it('reads and refreshes Account status while Stripe loading is pending', async () => {
    const loading = deferred<HostingStripe>();
    const loadStripeClient = vi.fn().mockReturnValue(loading.promise);
    const { fetchImpl } = setupApp({ loadStripeClient });
    await signIn();
    expect(
      screen.getByText('Loading secure payment authentication.')
    ).toBeTruthy();
    expect(
      screen.queryByText(/Stripe authentication is unavailable/)
    ).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Authorize first-invoice charge' })
    ).toBeNull();
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(2));
    expect(
      fetchImpl.mock.calls.every(
        ([, init]) => (init?.method ?? 'GET') === 'GET'
      )
    ).toBe(true);
  });

  it.each(['unchanged', 'replaced key', 'replaced loader'])(
    'binds an in-flight confirmation to its %s Stripe loading context',
    async (contextChange) => {
      const loading = deferred<HostingStripe>();
      const replacementLoading = deferred<HostingStripe>();
      const confirmation = deferred<Response>();
      const stripe: HostingStripe = {
        handleNextAction: vi.fn().mockResolvedValue({}),
      };
      const replacement: HostingStripe = {
        handleNextAction: vi.fn().mockResolvedValue({}),
      };
      const loader = vi
        .fn()
        .mockReturnValueOnce(loading.promise)
        .mockReturnValue(replacementLoading.promise);
      const replacementLoader = vi
        .fn()
        .mockReturnValue(replacementLoading.promise);
      const { api, fetchImpl, queries, rerender, sessionStore } = setupApp({
        loadStripeClient: loader,
      });
      const read = fetchImpl.getMockImplementation()!;
      fetchImpl.mockImplementation(async (input, init) => {
        if (String(input).endsWith('/reauthenticate')) {
          return new Response(
            JSON.stringify({
              evidenceId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
            }),
            { status: 200 }
          );
        }
        if (String(input).endsWith('/confirm')) return confirmation.promise;
        return read(input, init);
      });
      await signIn();
      await act(async () => {
        loading.resolve(stripe);
        await loading.promise;
      });
      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'primary-secret' },
      });
      fireEvent.click(screen.getByRole('checkbox'));
      fireEvent.click(
        screen.getByRole('button', { name: 'Authorize first-invoice charge' })
      );
      await waitFor(() =>
        expect(
          fetchImpl.mock.calls.filter(([input]) =>
            String(input).endsWith('/confirm')
          )
        ).toHaveLength(1)
      );

      if (contextChange !== 'unchanged') {
        rerender(
          <QueryClientProvider client={queries}>
            <App
              accountCheckoutRouteProps={{
                sessionStore,
                api,
                stripePublishableKey:
                  contextChange === 'replaced key'
                    ? 'pk_test_replaced'
                    : 'pk_test_firemud',
                loadStripeClient:
                  contextChange === 'replaced loader'
                    ? replacementLoader
                    : loader,
              }}
            />
          </QueryClientProvider>
        );
      }
      if (contextChange !== 'unchanged') {
        expect(
          screen.getByText('Loading secure payment authentication.')
        ).toBeTruthy();
        await act(async () => {
          replacementLoading.resolve(replacement);
          await replacementLoading.promise;
        });
      }
      await waitFor(() =>
        expect(
          screen.queryByText('Loading secure payment authentication.')
        ).toBeNull()
      );
      await act(async () => {
        confirmation.resolve(
          new Response(
            JSON.stringify({
              status: 'requires_action',
              clientSecret: 'pi_existing_secret_ephemeral',
            }),
            { status: 200 }
          )
        );
        await confirmation.promise;
      });
      if (contextChange === 'unchanged') {
        await waitFor(() =>
          expect(stripe.handleNextAction).toHaveBeenCalledExactlyOnceWith({
            clientSecret: 'pi_existing_secret_ephemeral',
          })
        );
      } else {
        await screen.findByText(
          /Stripe authentication is unavailable. Check Account status/
        );
        expect(stripe.handleNextAction).not.toHaveBeenCalled();
      }
      expect(replacement.handleNextAction).not.toHaveBeenCalled();
      expect(
        fetchImpl.mock.calls.filter(([input]) =>
          String(input).endsWith('/confirm')
        )
      ).toHaveLength(1);
      expect(
        fetchImpl.mock.calls.some(([input]) => String(input).endsWith('/renew'))
      ).toBe(false);
      expect(screen.queryByText(/Account confirmed and committed/)).toBeNull();
      expect(document.body.textContent).not.toContain(
        'pi_existing_secret_ephemeral'
      );
    }
  );

  it.each([0, 429, 502, 503])(
    'shows safe temporary feedback for sign-in status %i without retrying',
    async (status) => {
      const { api } = setupApp();
      vi.mocked(api.login).mockRejectedValue(
        new AccountControlUiApiError(status)
      );
      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'primary-secret' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));

      await screen.findByText(
        status === 429
          ? 'Account sign-in is temporarily unavailable. Try again later.'
          : /Account sign-in could not be confirmed/
      );
      expect(api.login).toHaveBeenCalledOnce();
      expect(vi.mocked(api.login).mock.calls[0][0].secret).toBe('');
      expect(
        (
          screen.getByLabelText(
            'Primary authentication secret'
          ) as HTMLInputElement
        ).value
      ).toBe('');
    }
  );

  it('re-enters a consumed one-time code and explicitly recovers the original sign-in', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    let original: { requestId: string; callerContextId: string } | undefined;
    login
      .mockImplementationOnce(
        async ({ requestId, callerContextId, secret }) => {
          expect(secret).toBe('012345');
          original = { requestId, callerContextId };
          throw new AccountControlUiApiError(0);
        }
      )
      .mockImplementationOnce(
        async ({ requestId, callerContextId, secret }) => {
          if (
            !original ||
            requestId !== original.requestId ||
            callerContextId !== original.callerContextId ||
            secret !== '012345'
          ) {
            throw new AccountControlUiApiError(401);
          }
          return {
            accountId,
            authToken: 'header.payload.signature',
            expiresAt: new Date(Date.now() + 60_000).toISOString(),
          };
        }
      );
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    const secret = screen.getByLabelText(
      'Primary authentication secret'
    ) as HTMLInputElement;
    fireEvent.change(secret, { target: { value: '012345' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));

    await screen.findByText(/re-enter the same secret and select Sign in/);
    expect(secret.value).toBe('');
    expect(login).toHaveBeenCalledOnce();
    expect(login.mock.calls[0][0].secret).toBe('');
    expect(
      (screen.getByRole('button', { name: 'Sign in' }) as HTMLButtonElement)
        .disabled
    ).toBe(true);

    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner.example.com' },
    });
    fireEvent.change(secret, { target: { value: 'unrelated-draft' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(
      /Check your email and primary authentication secret before signing in/
    );
    expect(login).toHaveBeenCalledOnce();
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });

    fireEvent.change(secret, { target: { value: '012345' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText('in_existing');
    expect(login).toHaveBeenCalledTimes(2);
    expect(login.mock.calls[1][0].secret).toBe('');
    expect(login.mock.calls[1][0].requestId).toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it('reports rate limiting on an exact recovery and preserves both original IDs', async () => {
    const { api, sessionStore } = setupApp();
    const login = vi.mocked(api.login);
    login
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockRejectedValueOnce(new AccountControlUiApiError(429));
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    const submit = () => {
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'fixture' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    };
    submit();
    await screen.findByText(/re-enter the same secret and select Sign in/);
    submit();
    await screen.findByText(
      /Account rate-limited this sign-in.*same secret or code/
    );
    expect(login).toHaveBeenCalledTimes(2);
    expect(
      screen.queryByText(/re-enter the same secret and select Sign in/)
    ).toBeNull();
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'invalid\u0000draft' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(
      'Check your email and primary authentication secret before signing in.'
    );
    expect(sessionStore.getLoginRecoveryRefusal('owner@example.com')).toBe(429);
    expect(login).toHaveBeenCalledTimes(2);
    submit();
    await screen.findByText('in_existing');
    expect(login).toHaveBeenCalledTimes(3);
    const ids = login.mock.calls.map(([request]) => [
      request.requestId,
      request.callerContextId,
    ]);
    expect(ids).toEqual([ids[0], ids[0], ids[0]]);
  });

  it('offers Start over after a recovery conflict without losing the original IDs', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    login
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockRejectedValueOnce(new AccountControlUiApiError(409));
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    const submit = () => {
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'fixture' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    };
    submit();
    await screen.findByText(/re-enter the same secret and select Sign in/);
    submit();
    await screen.findByText(
      /Account refused this retry.*Start over.*fresh code/
    );
    expect(screen.getByRole('button', { name: 'Start over' })).toBeTruthy();
    submit();
    await screen.findByText('in_existing');
    const ids = login.mock.calls.map(([request]) => [
      request.requestId,
      request.callerContextId,
    ]);
    expect(ids).toEqual([ids[0], ids[0], ids[0]]);
  });

  it.each([
    [409, false],
    [429, false],
    [409, true],
    [429, true],
  ])(
    'keeps exact-retry status %i across Back and Forward (settled while away: %s)',
    async (status, settledWhileAway) => {
      window.history.replaceState({}, '', '/');
      window.history.pushState({}, '', checkoutPath);
      const { api } = setupApp();
      const loginStatus = deferred<number>();
      const login = vi.mocked(api.login);
      login
        .mockRejectedValueOnce(new AccountControlUiApiError(0))
        .mockImplementationOnce(async () => {
          throw new AccountControlUiApiError(await loginStatus.promise);
        });
      const submit = () => {
        fireEvent.change(screen.getByLabelText('Account email'), {
          target: { value: 'owner@example.com' },
        });
        fireEvent.change(
          screen.getByLabelText('Primary authentication secret'),
          { target: { value: 'fixture' } }
        );
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
      };
      submit();
      await screen.findByText(/re-enter the same secret and select Sign in/);
      submit();
      await screen.findByText(/Recovering the original sign-in/);
      window.history.back();
      await screen.findByRole('heading', { name: 'Vite + React' });
      if (settledWhileAway) {
        await act(async () => loginStatus.resolve(status));
      }
      window.history.forward();
      if (!settledWhileAway) {
        await screen.findByText(/Recovering the original sign-in/);
        await act(async () => loginStatus.resolve(status));
      }
      const notice =
        status === 409
          ? /Account refused this retry.*Start over/
          : /Account rate-limited this sign-in.*Wait/;
      await screen.findByText(notice);
      expect(screen.getByRole('button', { name: 'Start over' })).toBeTruthy();
      submit();
      await screen.findByText('in_existing');
      const ids = login.mock.calls.map(([request]) => [
        request.requestId,
        request.callerContextId,
      ]);
      expect(ids).toEqual([ids[0], ids[0], ids[0]]);
      expect(screen.queryByText(notice)).toBeNull();
    }
  );

  it.each([401, 408, 429])(
    'keeps definitive sign-in status %i across Back and Forward',
    async (status) => {
      window.history.replaceState({}, '', '/');
      window.history.pushState({}, '', checkoutPath);
      const { api, sessionStore } = setupApp();
      const loginStatus = deferred<number>();
      vi.mocked(api.login).mockImplementationOnce(async () => {
        throw new AccountControlUiApiError(await loginStatus.promise);
      });
      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'fixture' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
      await screen.findByText(/Signing in to Account. You can wait/);
      window.history.back();
      await screen.findByRole('heading', { name: 'Vite + React' });
      window.history.forward();
      await screen.findByText(/Signing in to Account. You can wait/);
      await act(async () => loginStatus.resolve(status));
      const notice =
        status === 401
          ? /Sign-in could not be completed/
          : /Account sign-in is temporarily unavailable/;
      await screen.findByText(notice);
      expect(sessionStore.isLoginPending()).toBe(false);
      expect(
        (
          screen.getByLabelText(
            'Primary authentication secret'
          ) as HTMLInputElement
        ).value
      ).toBe('');
      act(() => sessionStore.signOut());
      expect(screen.queryByText(notice)).toBeNull();
    }
  );

  it('puts current draft validation ahead of an earlier sign-in refusal and clears it on edit', async () => {
    const { api, sessionStore } = setupApp();
    const login = vi.mocked(api.login);
    login.mockRejectedValueOnce(new AccountControlUiApiError(429));
    const email = screen.getByLabelText('Account email');
    const secret = screen.getByLabelText('Primary authentication secret');
    const submit = () =>
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: 'fixture' } });
    submit();
    await screen.findByText(/Account sign-in is temporarily unavailable/);
    expect(sessionStore.getSignInFailure()).toBe('unavailable');

    fireEvent.change(email, { target: { value: 'not-an-email' } });
    fireEvent.change(secret, { target: { value: 'fixture' } });
    submit();
    await screen.findByText(
      /Check your email and primary authentication secret before signing in/
    );
    expect(
      screen.queryByText(/Account sign-in is temporarily unavailable/)
    ).toBeNull();
    expect(login).toHaveBeenCalledTimes(1);

    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    expect(
      screen.queryByText(
        /Check your email and primary authentication secret before signing in/
      )
    ).toBeNull();
    submit();
    await screen.findByText('in_existing');
    expect(login).toHaveBeenCalledTimes(2);
  });

  it('clears a resolved credential denial on edit and submits the corrected international address', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    login.mockRejectedValueOnce(new AccountControlUiApiError(401));
    const email = screen.getByLabelText('Account email');
    const secret = screen.getByLabelText('Primary authentication secret');
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: 'fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(/Sign-in could not be completed/);
    fireEvent.change(email, { target: { value: 'jos├®@example.com' } });
    expect(screen.queryByText(/Sign-in could not be completed/)).toBeNull();
    fireEvent.change(secret, { target: { value: 'corrected-fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText('in_existing');
    expect(login.mock.calls[1][0].email).toBe('jos├®@example.com');
  });

  it('shows the first pending sign-in across route remount and recovers its original IDs', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    let loseFirstReply!: () => void;
    login.mockReturnValueOnce(
      new Promise((_, reject) => {
        loseFirstReply = () => reject(new AccountControlUiApiError(0));
      })
    );
    const fillSignIn = () => {
      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'fixture' },
      });
    };
    window.history.replaceState({}, '', '/');
    window.history.pushState({}, '', checkoutPath);
    fillSignIn();
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(/Signing in to Account. You can wait/);
    window.history.back();
    await waitFor(() =>
      expect(screen.queryByLabelText('Account email')).toBeNull()
    );
    window.history.forward();
    await screen.findByText(/Signing in to Account. You can wait/);
    const pending = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Signing in',
    });
    expect(pending.disabled).toBe(true);
    fireEvent.click(pending);
    expect(login).toHaveBeenCalledOnce();

    await act(async () => {
      loseFirstReply();
    });
    await screen.findByText(/re-enter the same secret and select Sign in/);
    const recoverySecret = screen.getByLabelText(
      'Primary authentication secret'
    ) as HTMLInputElement;
    const recoveryEmail = screen.getByLabelText('Account email');
    fireEvent.change(recoverySecret, { target: { value: 'fixture' } });
    const originalEmail = 'owner@example.com';
    for (let i = 1; i <= originalEmail.length; i += 1) {
      fireEvent.change(recoveryEmail, {
        target: { value: originalEmail.slice(0, i) },
      });
      expect(recoverySecret.value).toBe('fixture');
    }
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText('in_existing');
    expect(login.mock.calls[1][0].requestId).toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it('keeps the fresh-code instruction when Start over cancels a pending recovery', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    let release!: () => void;
    const canceled = new Promise<never>((_, reject) => {
      release = () => reject(new AccountControlUiApiError(0));
    });
    login
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockReturnValueOnce(canceled);
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    const secret = screen.getByLabelText('Primary authentication secret');
    fireEvent.change(secret, { target: { value: 'fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(/re-enter the same secret and select Sign in/);
    fireEvent.change(secret, { target: { value: 'fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(/Recovering the original sign-in/);
    fireEvent.click(screen.getByRole('button', { name: 'Start over' }));
    await act(async () => {
      release();
    });
    await screen.findByText(/Start a new sign-in.*request a fresh code/);
    expect(document.activeElement).toBe(screen.getByLabelText('Account email'));
    expect(screen.queryByText(/This sign-in attempt was replaced/)).toBeNull();
  });

  it('keeps recovery IDs after a locally rejected switch of sign-in draft', async () => {
    const originalSecret = 'original\u00a0fixture\u{1f642}';
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    const defaultLogin = login.getMockImplementation();
    if (!defaultLogin) throw new Error('fixture login missing');
    let submittedSecret: string | undefined;
    login.mockRejectedValueOnce(new AccountControlUiApiError(0));
    login.mockImplementationOnce(async (...args) => {
      submittedSecret = args[0].secret;
      return defaultLogin(...args);
    });
    const email = screen.getByLabelText('Account email');
    const secret = screen.getByLabelText('Primary authentication secret');
    const submit = () =>
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: originalSecret } });
    submit();
    await screen.findByText(/re-enter the same secret and select Sign in/);

    fireEvent.change(email, { target: { value: 'other@example.com' } });
    fireEvent.change(secret, { target: { value: 'invalid\u0000draft' } });
    submit();
    await screen.findByText(
      /Check your email and primary authentication secret/
    );
    expect(login).toHaveBeenCalledTimes(1);

    fireEvent.change(email, { target: { value: 'other\u00a0@example.com' } });
    fireEvent.change(secret, { target: { value: originalSecret } });
    submit();
    await screen.findByText(
      /Check your email and primary authentication secret/
    );
    expect(login).toHaveBeenCalledTimes(1);

    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: originalSecret } });
    submit();
    await screen.findByRole('heading', { name: 'Hosting checkout' });
    expect(login).toHaveBeenCalledTimes(2);
    expect(submittedSecret).toBe(originalSecret);
    expect(login.mock.calls[1][0].requestId).toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it('restores focus only if subscription navigation removes the focused checkout control', async () => {
    const { api, sessionStore } = setupApp();
    await act(async () => {
      await sessionStore.signIn(api, {
        email: 'owner@example.com',
        secret: 'fixture',
      });
    });
    const heading = screen.getByRole('heading', { name: 'Hosting checkout' });
    const navigate = (pathname: string) => {
      act(() => {
        window.history.pushState({}, '', pathname);
        window.dispatchEvent(new PopStateEvent('popstate'));
      });
    };
    const status = await screen.findByRole('button', {
      name: /Check Account status/i,
    });
    status.focus();
    navigate(
      '/account/subscriptions/22222222-2222-4222-8222-222222222222/checkout'
    );
    expect(document.activeElement).toBe(heading);
    const signOut = screen.getByRole('button', { name: 'Sign out' });
    signOut.focus();
    navigate(checkoutPath);
    expect(document.activeElement).toBe(signOut);
  });

  it('allows a deliberate fresh sign-in for another email during recovery', async () => {
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    login.mockRejectedValueOnce(new AccountControlUiApiError(0));
    const email = screen.getByLabelText('Account email');
    const secret = screen.getByLabelText('Primary authentication secret');
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: 'original-fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText(/re-enter the same secret and select Sign in/);
    fireEvent.change(email, { target: { value: 'other@example.com' } });
    fireEvent.change(secret, { target: { value: 'other-fixture' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByRole('heading', { name: 'Hosting checkout' });
    expect(login).toHaveBeenCalledTimes(2);
    expect(login.mock.calls[1][0].email).toBe('other@example.com');
    expect(login.mock.calls[1][0].requestId).not.toBe(
      login.mock.calls[0][0].requestId
    );
  });

  it.each([false, true])(
    'keeps a distinct account draft after original expiry without rebinding it (switch back: %s)',
    async (switchBack) => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
      const { api } = setupApp();
      const login = vi.mocked(api.login);
      login.mockRejectedValueOnce(new AccountControlUiApiError(0));
      const email = screen.getByLabelText('Account email');
      const secret = screen.getByLabelText(
        'Primary authentication secret'
      ) as HTMLInputElement;
      fireEvent.change(email, { target: { value: 'owner@example.com' } });
      fireEvent.change(secret, { target: { value: 'first-fixture' } });
      await act(async () =>
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
      );
      fireEvent.change(email, { target: { value: 'other@example.com' } });
      fireEvent.change(secret, { target: { value: 'other-fixture' } });
      act(() => vi.advanceTimersByTime(60_000));
      expect(secret.value).toBe('other-fixture');
      if (switchBack) {
        fireEvent.change(email, { target: { value: 'owner@example.com' } });
        expect(secret.value).toBe('');
        expect(login).toHaveBeenCalledOnce();
      } else {
        await act(async () =>
          fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
        );
        expect(login).toHaveBeenCalledTimes(2);
        expect(login.mock.calls[1][0].email).toBe('other@example.com');
        expect(login.mock.calls[1][0].requestId).not.toBe(
          login.mock.calls[0][0].requestId
        );
      }
    }
  );

  it.each([
    ['', 'other@example.com'],
    ['o', 'other@example.com'],
    ['o', 'owner@example.com'],
  ])(
    'keeps an unbound recovery draft entered at %s scoped to the original address when selecting %s',
    async (partialEmail, selectedEmail) => {
      const { api, sessionStore } = setupApp();
      const login = vi.mocked(api.login);
      login.mockRejectedValueOnce(new AccountControlUiApiError(0));
      const email = screen.getByLabelText('Account email');
      const secret = screen.getByLabelText(
        'Primary authentication secret'
      ) as HTMLInputElement;
      fireEvent.change(email, { target: { value: 'owner@example.com' } });
      fireEvent.change(secret, { target: { value: 'fixture' } });
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
      await screen.findByText(/re-enter the same secret and select Sign in/);

      fireEvent.change(email, { target: { value: partialEmail } });
      fireEvent.change(secret, { target: { value: 'fixture' } });
      fireEvent.change(email, { target: { value: selectedEmail } });
      expect(secret.value).toBe('fixture');
      if (selectedEmail === 'other@example.com') {
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
        await screen.findByText(
          /Enter the original email to recover that sign-in/
        );
        expect(secret.value).toBe('');
      }
      expect(sessionStore.canRetrySignIn('owner@example.com')).toBe(true);
      expect(login).toHaveBeenCalledOnce();
    }
  );

  it('clears an unbound recovery draft before an email edit can drop the expiry marker', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
    const { api } = setupApp();
    const login = vi.mocked(api.login);
    login.mockRejectedValueOnce(new AccountControlUiApiError(0));
    const email = screen.getByLabelText('Account email');
    const secret = screen.getByLabelText(
      'Primary authentication secret'
    ) as HTMLInputElement;
    fireEvent.change(email, { target: { value: 'owner@example.com' } });
    fireEvent.change(secret, { target: { value: 'fixture' } });
    await act(async () =>
      fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    );
    fireEvent.change(email, { target: { value: '' } });
    fireEvent.change(secret, { target: { value: 'fixture' } });
    await act(async () => {
      vi.advanceTimersByTime(60_000);
      fireEvent.change(email, { target: { value: 'other@example.com' } });
      fireEvent.change(email, { target: { value: 'o' } });
      fireEvent.change(email, { target: { value: 'owner@example.com' } });
    });
    expect(secret.value).toBe('');
    expect(
      screen.getByRole<HTMLButtonElement>('button', { name: 'Sign in' })
        .disabled
    ).toBe(true);
    expect(login).toHaveBeenCalledOnce();
  });

  it.each([false, true])(
    'accepts a fresh replacement code after displayed recovery expiry (code entered first: %s)',
    async (codeFirst) => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
      const { api } = setupApp();
      const login = vi.mocked(api.login);
      login.mockRejectedValueOnce(new AccountControlUiApiError(0));
      const email = screen.getByLabelText('Account email');
      const secret = screen.getByLabelText(
        'Primary authentication secret'
      ) as HTMLInputElement;
      fireEvent.change(email, { target: { value: 'owner@example.com' } });
      fireEvent.change(secret, { target: { value: 'old-fixture' } });
      await act(async () =>
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
      );
      if (codeFirst) fireEvent.change(email, { target: { value: '' } });
      fireEvent.change(secret, { target: { value: 'old-fixture' } });
      await act(async () => vi.advanceTimersByTime(60_000));
      expect(
        screen.getByText(
          /This browser can no longer retry the original sign-in/
        )
      ).toBeTruthy();
      expect(secret.value).toBe('');
      fireEvent.change(secret, { target: { value: 'fresh-fixture' } });
      if (codeFirst) {
        fireEvent.change(email, { target: { value: 'owner@example.com' } });
        expect(secret.value).toBe('fresh-fixture');
      }
      await act(async () =>
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
      );
      expect(login).toHaveBeenCalledTimes(2);
      expect(login.mock.calls[1][0].requestId).not.toBe(
        login.mock.calls[0][0].requestId
      );
    }
  );

  it.each([false, true])(
    'refuses a recovery secret after expiry (secret entered first: %s)',
    async (secretFirst) => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
      const { api } = setupApp();
      const login = vi.mocked(api.login);
      login.mockRejectedValue(new AccountControlUiApiError(0));

      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      const secret = screen.getByLabelText(
        'Primary authentication secret'
      ) as HTMLInputElement;
      fireEvent.change(secret, { target: { value: 'one-time-code' } });
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
        await Promise.resolve();
        await Promise.resolve();
      });

      expect(
        screen.getByText(/re-enter the same secret and select Sign in/)
      ).toBeTruthy();
      expect(secret.value).toBe('');
      expect(login.mock.calls[0][0].secret).toBe('');
      const email = screen.getByLabelText('Account email');
      if (secretFirst) fireEvent.change(email, { target: { value: '' } });
      fireEvent.change(secret, { target: { value: 'one-time-code' } });
      if (secretFirst)
        fireEvent.change(email, { target: { value: 'owner@example.com' } });

      await act(async () => {
        vi.advanceTimersByTime(60_001);
        fireEvent.change(secret, { target: { value: 'edited-code' } });
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
      });

      expect(secret.value).toBe('');
      expect(screen.getByRole('status').textContent).toBe(
        'This browser can no longer retry the original sign-in. Start a new sign-in. If you use email codes, request a fresh code in a connected Telnet game client with a public world available: use WORLDS, then LOGIN <email>.'
      );
      expect(login).toHaveBeenCalledOnce();
      expect(login.mock.calls[0][0]).toMatchObject({
        email: 'owner@example.com',
        secret: '',
      });
      fireEvent.change(secret, { target: { value: 'fresh-code' } });
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
        await Promise.resolve();
      });
      expect(login).toHaveBeenCalledTimes(2);
      expect(login.mock.calls[1][0].requestId).not.toBe(
        login.mock.calls[0][0].requestId
      );
    }
  );

  it.each(['navigation', 'replacement login'])(
    'restores only the server original operation after %s before a confirmation row exists',
    async (interruption) => {
      const { fetchImpl } = setupApp();
      let original: string | null = null;
      const openingEvidence = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
      const freshEvidence = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
      const proofs: Array<Record<string, unknown>> = [];
      const renewals: Array<Record<string, unknown>> = [];
      let confirmations = 0;
      fetchImpl.mockImplementation(async (input, init) => {
        const path = new URL(String(input)).pathname;
        if ((init?.method ?? 'GET') === 'GET') {
          return Response.json({
            ...firstInvoice,
            preRowOriginalRequestId: original,
          });
        }
        const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
        if (path.endsWith('/reauthenticate')) {
          proofs.push(body);
          const binding = body.billingBinding as Record<string, unknown>;
          if (original === null) original = binding.originalRequestId as string;
          return Response.json({
            evidenceId: proofs.length === 1 ? openingEvidence : freshEvidence,
          });
        }
        if (path.endsWith('/confirm')) {
          confirmations += 1;
          return new Response(null, { status: 409 });
        }
        if (path.endsWith('/renew')) {
          renewals.push(body);
          return Response.json({ status: 'processing', clientSecret: null });
        }
        return new Response(null, { status: 404 });
      });
      await signIn();
      async function authorize() {
        fireEvent.change(screen.getByLabelText('Account email'), {
          target: { value: 'owner@example.com' },
        });
        fireEvent.change(
          screen.getByLabelText('Primary authentication secret'),
          { target: { value: 'fresh-primary-secret' } }
        );
        fireEvent.click(screen.getByRole('checkbox'));
        fireEvent.click(
          screen.getByRole('button', {
            name: /Authorize first-invoice charge|Resume exact confirmation/,
          })
        );
      }
      await authorize();
      await screen.findByRole('button', { name: 'Renew exact authorization' });
      expect(proofs).toHaveLength(1);
      expect(confirmations).toBe(1);
      if (interruption === 'navigation') {
        act(() => {
          window.history.pushState({}, '', '/');
          window.dispatchEvent(new PopStateEvent('popstate'));
        });
        await screen.findByRole('heading', { name: 'Vite + React' });
        act(() => {
          window.history.pushState({}, '', checkoutPath);
          window.dispatchEvent(new PopStateEvent('popstate'));
        });
      } else {
        fireEvent.click(screen.getByRole('button', { name: 'Sign out' }));
        await screen.findByRole('heading', { name: 'Sign in to Account' });
        await signIn();
      }
      const renew = await screen.findByRole('button', {
        name: 'Renew exact authorization',
      });
      expect(screen.queryByRole('checkbox')).toBeNull();
      expect(
        screen.queryByLabelText('Primary authentication secret')
      ).toBeNull();
      expect(proofs).toHaveLength(1);
      expect(renewals).toHaveLength(0);
      fireEvent.click(renew);
      expect((screen.getByRole('checkbox') as HTMLInputElement).checked).toBe(
        false
      );
      expect(
        (
          screen.getByLabelText(
            'Primary authentication secret'
          ) as HTMLInputElement
        ).value
      ).toBe('');
      await authorize();
      await waitFor(() => expect(renewals).toHaveLength(1));
      expect(confirmations).toBe(1);
      expect(proofs).toHaveLength(2);
      expect(renewals[0]).toMatchObject({
        requestId: original,
        expectedAuthorizationVersion: 0,
        reauthenticationEvidenceId: freshEvidence,
        acceptCharge: true,
      });
      expect(renewals[0].authorizationRequestId).not.toBe(original);
      expect(renewals[0].authorizationRequestId).toBe(
        proofs[1].confirmationRequestId
      );
      expect(proofs[1].requestId).not.toBe(proofs[0].requestId);
      expect(proofs[1].billingBinding).toMatchObject({
        originalRequestId: original,
        authorizationPurpose: 'PRE_ROW_RENEWAL',
        expectedAuthorizationVersion: 0,
      });
    }
  );

  it('handles browser Back and Forward by remounting read-only checkout without confirming', async () => {
    window.history.replaceState({}, '', '/');
    window.history.pushState({}, '', checkoutPath);
    const { fetchImpl } = setupApp();
    await signIn();
    expect(fetchImpl).toHaveBeenCalledOnce();

    window.history.back();
    expect(
      await screen.findByRole('heading', { name: 'Vite + React' })
    ).toBeTruthy();
    expect(window.location.pathname).toBe('/');

    window.history.forward();
    await screen.findByText('in_existing');
    expect(window.location.pathname).toBe(checkoutPath);
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledTimes(2));
    expect(
      fetchImpl.mock.calls.some(([input]) =>
        String(input).includes('/first-invoice/confirm')
      )
    ).toBe(false);
  });

  it('keeps the current Stripe handle after an older load resolves without auto-authorizing', async () => {
    const stripeA: HostingStripe = { handleNextAction: vi.fn() };
    const stripeB: HostingStripe = { handleNextAction: vi.fn() };
    const stripeC: HostingStripe = {
      handleNextAction: vi.fn().mockResolvedValue({}),
    };
    const loadCDeferred = deferred<HostingStripe>();
    const loadA = vi
      .fn()
      .mockResolvedValueOnce(stripeA)
      .mockReturnValueOnce(loadCDeferred.promise);
    const { api, fetchImpl, queries, rerender, sessionStore } = setupApp({
      loadStripeClient: loadA,
    });
    const read = fetchImpl.getMockImplementation()!;
    fetchImpl.mockImplementation(async (input, init) => {
      if (String(input).endsWith('/reauthenticate')) {
        return new Response(
          JSON.stringify({
            evidenceId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
          }),
          { status: 200 }
        );
      }
      if (String(input).endsWith('/confirm')) {
        return new Response(
          JSON.stringify({
            status: 'requires_action',
            clientSecret: 'pi_existing_secret_ephemeral',
          }),
          { status: 200 }
        );
      }
      return read(input, init);
    });
    await signIn();
    expect(screen.getByText('Hosting first invoice')).toBeTruthy();

    const loadBDeferred = deferred<HostingStripe>();
    const loadB = vi.fn().mockReturnValue(loadBDeferred.promise);
    const renderWith = (
      key: string,
      loadStripeClient: (publishableKey: string) => Promise<HostingStripe>
    ) =>
      rerender(
        <QueryClientProvider client={queries}>
          <App
            accountCheckoutRouteProps={{
              sessionStore,
              api,
              stripePublishableKey: key,
              loadStripeClient,
            }}
          />
        </QueryClientProvider>
      );

    renderWith('pk_test_replaced', loadB);
    expect(screen.getByText('Hosting first invoice')).toBeTruthy();
    expect(
      screen.getByText('Loading secure payment authentication.')
    ).toBeTruthy();
    await waitFor(() => expect(loadB).toHaveBeenCalledWith('pk_test_replaced'));

    renderWith('pk_test_firemud', loadA);
    expect(
      screen.queryByRole('button', { name: 'Authorize first-invoice charge' })
    ).toBeNull();
    await waitFor(() => expect(loadA).toHaveBeenCalledTimes(2));

    await act(async () => {
      loadCDeferred.resolve(stripeC);
      await loadCDeferred.promise;
    });
    await screen.findByRole('button', {
      name: 'Authorize first-invoice charge',
    });
    await act(async () => {
      loadBDeferred.resolve(stripeB);
      await loadBDeferred.promise;
    });
    expect(
      screen.getByRole('button', { name: 'Authorize first-invoice charge' })
    ).toBeTruthy();
    expect(
      fetchImpl.mock.calls.some(([input]) => String(input).includes('/confirm'))
    ).toBe(false);
    expect(stripeA.handleNextAction).not.toHaveBeenCalled();
    expect(stripeB.handleNextAction).not.toHaveBeenCalled();
    expect(stripeC.handleNextAction).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(
      screen.getByRole('button', { name: 'Authorize first-invoice charge' })
    );
    await waitFor(() =>
      expect(stripeC.handleNextAction).toHaveBeenCalledExactlyOnceWith({
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    expect(stripeA.handleNextAction).not.toHaveBeenCalled();
    expect(stripeB.handleNextAction).not.toHaveBeenCalled();
  });

  it('unmounts the checkout and returns to login when Account rejects the current bearer', async () => {
    const { sessionStore, fetchImpl } = setupApp({ invoiceStatus: 403 });
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    await waitFor(() => expect(fetchImpl).toHaveBeenCalledOnce());
    await waitFor(() => expect(sessionStore.getSession()).toBeNull());
    await screen.findByRole('heading', { name: 'Sign in to Account' });
    expect(screen.queryByText('Hosting first invoice')).toBeNull();
  });
});
