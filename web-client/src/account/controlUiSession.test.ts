// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AccountControlUiApiError,
  type AccountControlUiApi,
  type AccountControlUiLoginRequest,
} from '../api/accountControlUi';
import { authenticationErrorCode } from '../api/hostingFirstInvoice';
import {
  accountCheckoutOwnerTimeoutMs,
  accountCheckoutPaymentTimeoutMs,
  ControlUiSessionError,
  createControlUiSessionStore,
} from './controlUiSession';

const origin = 'https://gateway.example.test';
const accountId = '11111111-1111-4111-8111-111111111111';
const subscriptionId = '22222222-2222-4222-8222-222222222222';
const authToken = 'header.payload.signature';
const stores = new Set<ReturnType<typeof createControlUiSessionStore>>();

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

function ids() {
  const values = [
    '33333333-3333-4333-8333-333333333333',
    '44444444-4444-4444-8444-444444444444',
    '55555555-5555-4555-8555-555555555555',
    '66666666-6666-4666-8666-666666666666',
    '77777777-7777-4777-8777-777777777777',
    '88888888-8888-4888-8888-888888888888',
    '99999999-9999-4999-8999-999999999999',
  ];
  let index = 0;
  return () => values[index++] ?? 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
}

function successfulLogin(
  expiresAt = new Date(Date.now() + 60_000).toISOString()
) {
  return {
    accountId,
    authToken,
    expiresAt,
  };
}

function makeStore(
  options: {
    fetchImpl?: typeof fetch;
    now?: () => number;
    monotonicNow?: () => number;
    clearQueryCache?: () => void;
  } = {}
) {
  const store = createControlUiSessionStore({
    origin: () => origin,
    fetchImpl: options.fetchImpl ?? vi.fn<typeof fetch>(),
    now: options.now,
    monotonicNow: options.monotonicNow,
    idFactory: ids(),
    clearQueryCache: options.clearQueryCache,
  });
  stores.add(store);
  return store;
}

function loginApi(result = successfulLogin()): AccountControlUiApi {
  return {
    login: vi.fn<AccountControlUiApi['login']>().mockResolvedValue(result),
  };
}

function getRequest(
  url = new URL(
    `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice`,
    origin
  )
) {
  return {
    url,
    init: { method: 'GET', headers: { Accept: 'application/json' } },
  };
}

afterEach(() => {
  for (const store of stores) store.signOut();
  stores.clear();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('memory-only control-ui session owner', () => {
  it('uses one login attempt with stable IDs and attaches the current bearer only to the exact owner read', async () => {
    const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(JSON.stringify({ state: 'AWAITING_PAYMENT' }), {
        status: 200,
      })
    );
    const store = makeStore({ fetchImpl });
    const sentLoginRequests: AccountControlUiLoginRequest[] = [];
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockImplementation(async (request) => {
        sentLoginRequests.push({ ...request });
        return successfulLogin();
      });
    const api: AccountControlUiApi = { login };

    const session = await store.signIn(api, {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const [loginRequest] = sentLoginRequests;
    expect(login).toHaveBeenCalledOnce();
    expect(loginRequest).toMatchObject({
      requestId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
      callerContextId: expect.stringMatching(/^[0-9a-f-]{36}$/i),
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    expect(login.mock.calls[0][0].secret).toBe('');
    expect(session).not.toHaveProperty('authToken');

    const { url, init } = getRequest();
    const response = await store.authenticatedRequest(url, init);
    expect(await response.json()).toEqual({ state: 'AWAITING_PAYMENT' });
    expect(fetchImpl).toHaveBeenCalledOnce();
    const [sentUrl, sentInit] = fetchImpl.mock.calls[0];
    expect(sentUrl).toEqual(url);
    expect(new Headers(sentInit?.headers).get('authorization')).toBe(
      `Bearer ${authToken}`
    );
    expect(sentInit).toMatchObject({
      method: 'GET',
      credentials: 'omit',
      cache: 'no-store',
      redirect: 'error',
      referrerPolicy: 'no-referrer',
      mode: 'same-origin',
    });
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it('rejects cross-origin, non-HTTPS, wrong-route, and caller-supplied bearer requests before dispatch', async () => {
    const fetchImpl = vi.fn<typeof fetch>();
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });

    const cases = [
      getRequest(
        new URL(
          `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice`,
          'https://attacker.example.test'
        )
      ),
      getRequest(
        new URL(
          `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice`,
          'http://gateway.example.test'
        )
      ),
      getRequest(new URL('/api/account/auth/logout', origin)),
      {
        ...getRequest(),
        init: {
          method: 'GET',
          headers: {
            Accept: 'application/json',
            Authorization: 'Bearer caller-supplied',
          },
        },
      },
    ];

    for (const { url, init } of cases) {
      await expect(
        store.authenticatedRequest(url, init)
      ).rejects.toBeInstanceOf(ControlUiSessionError);
    }
    expect(fetchImpl).not.toHaveBeenCalled();
  });

  it('clears local auth and query state on expiry and sign-out', async () => {
    vi.useFakeTimers();
    const clearQueryCache = vi.fn();
    const store = makeStore({ clearQueryCache });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    expect(store.getSession()).not.toBeNull();

    const countBeforeExpiry = clearQueryCache.mock.calls.length;
    vi.advanceTimersByTime(60_001);
    expect(store.getSession()).toBeNull();
    expect(clearQueryCache).toHaveBeenCalledTimes(countBeforeExpiry + 1);

    const secondStore = makeStore({ clearQueryCache });
    await secondStore.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const countBeforeSignOut = clearQueryCache.mock.calls.length;
    secondStore.signOut();
    expect(secondStore.getSession()).toBeNull();
    expect(clearQueryCache.mock.calls.length).toBe(countBeforeSignOut + 1);
  });

  it('clears the session at its elapsed deadline despite a wall-clock rollback', async () => {
    const initialTime = 1_700_000_000_000;
    let now = initialTime;
    let elapsed = 0;
    vi.useFakeTimers({ now: initialTime });
    const clearQueryCache = vi.fn();
    const store = makeStore({
      now: () => now,
      monotonicNow: () => elapsed,
      clearQueryCache,
    });
    await store.signIn(
      loginApi(successfulLogin(new Date(initialTime + 60_000).toISOString())),
      { email: 'owner@example.com', secret: 'primary-secret' }
    );
    const clearQueryCacheCalls = clearQueryCache.mock.calls.length;

    now = initialTime - 100_000;
    elapsed = 59_999;
    vi.advanceTimersByTime(59_999);
    expect(store.getSession()).not.toBeNull();
    expect(clearQueryCache).toHaveBeenCalledTimes(clearQueryCacheCalls);

    elapsed += 1;
    vi.advanceTimersByTime(1);

    expect(store.getSession()).toBeNull();
    expect(clearQueryCache.mock.calls.length).toBe(clearQueryCacheCalls + 1);
  });

  it.each([false, true])(
    'publishes snapshot-observed expiry asynchronously only for the same session (replacement: %s)',
    async (replace) => {
      let observed = 1_700_000_000_000;
      const clearQueryCache = vi.fn();
      const store = makeStore({ now: () => observed, clearQueryCache });
      const credentials = { email: 'owner@example.com', secret: 'fixture' };
      await store.signIn(
        loginApi(successfulLogin(new Date(observed + 60_000).toISOString())),
        credentials
      );
      clearQueryCache.mockClear();
      const changed = vi.fn();
      const unsubscribe = store.subscribe(changed);
      try {
        observed += 60_000;
        expect(store.getSession()).toBeNull();
        expect(store.getSessionEndReason()).toBe('expired');
        expect(changed).not.toHaveBeenCalled();
        expect(clearQueryCache).not.toHaveBeenCalled();
        if (replace) {
          const next = await store.signIn(
            loginApi(
              successfulLogin(new Date(observed + 60_000).toISOString())
            ),
            credentials
          );
          expect(store.getSession()).toEqual(next);
        } else {
          await Promise.resolve();
          expect(changed).toHaveBeenCalledOnce();
          expect(clearQueryCache).toHaveBeenCalledOnce();
          expect(store.getSession()).toBeNull();
        }
      } finally {
        unsubscribe();
      }
    }
  );

  it('does not restore a session after expiry has already been observed', async () => {
    let time = 1_700_000_000_000;
    vi.useFakeTimers({ now: time });
    const fetchImpl = vi.fn<typeof fetch>();
    const store = makeStore({ now: () => time, fetchImpl });
    await store.signIn(
      loginApi(successfulLogin(new Date(time + 60_000).toISOString())),
      { email: 'owner@example.com', secret: 'primary-secret' }
    );
    time += 60_000;
    expect(store.getSession()).toBeNull();
    time -= 10_000;
    expect(store.getSession()).toBeNull();
    const { url, init } = getRequest();
    await expect(store.authenticatedRequest(url, init)).rejects.toMatchObject({
      code: 'SESSION_EXPIRED',
    });
    expect(fetchImpl).not.toHaveBeenCalled();
  });

  it('keeps an ordinary 503 session but clears it after an authentication rejection', async () => {
    const fetchImpl = vi
      .fn<typeof fetch>()
      .mockResolvedValue(
        new Response('private error details', { status: 503 })
      );
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const { url, init } = getRequest();
    const unavailable = await store.authenticatedRequest(url, init);
    expect(unavailable.status).toBe(503);
    expect(store.getSession()).not.toBeNull();

    fetchImpl.mockResolvedValue(
      new Response('private error details', { status: 401 })
    );
    await expect(store.authenticatedRequest(url, init)).rejects.toMatchObject({
      code: 'AUTH_REJECTED',
    });
    expect(store.getSession()).toBeNull();
  });

  it.each(['AUTH_INVALID_CREDENTIALS', 'INVALID_CREDENTIALS'])(
    'keeps a valid bearer after reauthentication returns %s',
    async (code) => {
      const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(
        new Response(
          JSON.stringify({
            status: 'ERROR',
            data: null,
            error: { code, message: 'Invalid credentials' },
          }),
          {
            status: 401,
            headers: { 'Content-Type': 'application/json' },
          }
        )
      );
      const store = makeStore({ fetchImpl });
      const session = await store.signIn(loginApi(), {
        email: 'owner@example.com',
        secret: 'primary-secret',
      });
      const url = new URL(
        `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/reauthenticate`,
        origin
      );

      const caller = new AbortController();
      const response = await store.authenticatedRequest(url, {
        signal: caller.signal,
        method: 'POST',
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
        },
        body: '{}',
      });

      expect(response.status).toBe(401);
      expect(await authenticationErrorCode(response)).toBe(code);
      expect(store.getSession()).toEqual(session);
      expect(
        new Headers(fetchImpl.mock.calls[0][1]?.headers).get('authorization')
      ).toBe(`Bearer ${authToken}`);
      caller.abort();
      await expect(authenticationErrorCode(response)).rejects.toMatchObject({
        code: 'REQUEST_CANCELLED',
      });
      await expect(response.json()).rejects.toMatchObject({
        code: 'REQUEST_CANCELLED',
      });
      expect(store.getSession()).toEqual(session);

      store.signOut();
      await expect(authenticationErrorCode(response)).rejects.toMatchObject({
        code: 'SESSION_REPLACED',
      });
    }
  );

  it.each([null, JSON.stringify({ code: 'AUTH_SESSION_REVOKED' })])(
    'still clears the bearer for a reauthentication session rejection (%s)',
    async (body) => {
      const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(
        new Response(body, {
          status: 401,
          headers: { 'Content-Type': 'application/json' },
        })
      );
      const store = makeStore({ fetchImpl });
      await store.signIn(loginApi(), {
        email: 'owner@example.com',
        secret: 'primary-secret',
      });
      const url = new URL(
        `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/reauthenticate`,
        origin
      );

      await expect(
        store.authenticatedRequest(url, {
          method: 'POST',
          headers: {
            Accept: 'application/json',
            'Content-Type': 'application/json',
          },
          body: '{}',
        })
      ).rejects.toMatchObject({ code: 'AUTH_REJECTED' });
      expect(store.getSession()).toBeNull();
    }
  );

  it('enforces the owner POST budget on encoded UTF-8 before dispatch', async () => {
    const fetchImpl = vi.fn<typeof fetch>();
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'fixture',
    });
    const url = new URL(
      `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/reauthenticate`,
      origin
    );
    await expect(
      store.authenticatedRequest(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ description: '界'.repeat(6000) }),
      })
    ).rejects.toMatchObject({ code: 'REQUEST_FAILED' });
    expect(fetchImpl).not.toHaveBeenCalled();
  });

  it('caps a skewed local session at the original elapsed issuance attempt, even after an exact retry', async () => {
    let elapsed = 0;
    const wall = Date.now();
    const store = makeStore({ now: () => wall, monotonicNow: () => elapsed });
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockResolvedValueOnce(
        successfulLogin(new Date(wall + 15 * 60_000).toISOString())
      );
    const credentials = { email: 'owner@example.com', secret: 'fixture' };
    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      status: 0,
    });
    elapsed = 30_000;
    await store.signIn(
      { login },
      credentials,
      store.getLoginRecoveryRequestId(credentials.email)
    );
    expect(login.mock.calls[0][0].requestId).toBe(
      login.mock.calls[1][0].requestId
    );
    elapsed = 298_999;
    expect(store.getSession()).not.toBeNull();
    elapsed = 299_000;
    expect(store.getSession()).toBeNull();
  });

  it('marks a late uncertain first login expired without retaining IDs', async () => {
    let elapsed = 0;
    const store = makeStore({ monotonicNow: () => elapsed });
    const loginReply = deferred<void>();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockImplementation(async () => {
        await loginReply.promise;
        throw new AccountControlUiApiError(0);
      });
    const credentials = { email: 'owner@example.com', secret: 'fixture' };
    const failure = expect(
      store.signIn({ login }, credentials)
    ).rejects.toMatchObject({ code: 'LOGIN_RECOVERY_EXPIRED' });
    elapsed = 59_000;
    loginReply.resolve(undefined);
    await failure;
    expect(store.hasExpiredLoginRecovery(credentials.email)).toBe(true);
    expect(store.getLoginRecoveryRequestId(credentials.email)).toBeNull();
  });

  it('keeps a pending retry moving and notifies the next subscriber if one throws', async () => {
    const store = makeStore();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockResolvedValueOnce(successfulLogin());
    const credentials = { email: 'owner@example.com', secret: 'fixture' };
    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      status: 0,
    });
    const throwing = store.subscribe(() => {
      if (store.isLoginRecoveryPending()) throw new Error('fixture');
    });
    const observed = vi.fn(() => store.isLoginRecoveryPending());
    const listening = store.subscribe(observed);
    try {
      await store.signIn(
        { login },
        credentials,
        store.getLoginRecoveryRequestId(credentials.email)
      );
      expect(observed.mock.results.some((value) => value.value === true)).toBe(
        true
      );
      expect(store.getSession()).not.toBeNull();
    } finally {
      throwing();
      listening();
    }
  });

  it('does not return a session a subscriber replaced during publication', async () => {
    const store = makeStore();
    const unsubscribe = store.subscribe(() => {
      if (store.getSession()) store.signOut();
    });
    try {
      await expect(
        store.signIn(loginApi(), {
          email: 'owner@example.com',
          secret: 'fixture',
        })
      ).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
      expect(store.getSession()).toBeNull();
    } finally {
      unsubscribe();
    }
  });

  it('still aborts detached owner work when sign-out notification throws', async () => {
    const pending = deferred<Response>();
    const fetchImpl = vi.fn<typeof fetch>().mockReturnValue(pending.promise);
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'fixture',
    });
    const { url, init } = getRequest();
    const request = store.authenticatedRequest(url, init);
    const unsubscribe = store.subscribe(() => {
      throw new Error('fixture subscriber error');
    });
    try {
      expect(() => store.signOut()).not.toThrow();
      await expect(request).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
      expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    } finally {
      unsubscribe();
    }
  });

  it('preserves the session if a reauthentication denial body is lost', async () => {
    const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(
        new ReadableStream({
          start: (stream) =>
            stream.error(new Error('fixture stream interruption')),
        }),
        {
          status: 401,
          headers: { 'Content-Type': 'application/json' },
        }
      )
    );
    const store = makeStore({ fetchImpl });
    const session = await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'fixture',
    });
    const url = new URL(
      `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/reauthenticate`,
      origin
    );
    await expect(
      store.authenticatedRequest(url, {
        method: 'POST',
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
        },
        body: '{}',
      })
    ).rejects.toMatchObject({ code: 'REQUEST_FAILED' });
    expect(store.getSession()).toEqual(session);
  });

  it('preserves the session when a nonempty reauthentication refusal cannot be decoded', async () => {
    const fetchImpl = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response('{"error":', { status: 401 }));
    const store = makeStore({ fetchImpl });
    const session = await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'fixture',
    });
    const url = new URL(
      `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/reauthenticate`,
      origin
    );
    await expect(
      store.authenticatedRequest(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      })
    ).rejects.toMatchObject({ code: 'REQUEST_FAILED' });
    expect(store.getSession()).toEqual(session);
  });

  it('does not treat a credential code on an owner read as a reauthentication denial', async () => {
    const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(
        JSON.stringify({
          status: 'ERROR',
          data: null,
          error: {
            code: 'AUTH_INVALID_CREDENTIALS',
            message: 'Invalid credentials',
          },
        }),
        { status: 401, headers: { 'Content-Type': 'application/json' } }
      )
    );
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const { url, init } = getRequest();

    await expect(store.authenticatedRequest(url, init)).rejects.toMatchObject({
      code: 'AUTH_REJECTED',
    });
    expect(store.getSession()).toBeNull();
  });

  it('times out a stalled owner fetch and ignores its late auth rejection', async () => {
    vi.useFakeTimers();
    const pending = deferred<Response>();
    const fetchImpl = vi
      .fn<typeof fetch>()
      .mockReturnValueOnce(pending.promise)
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ state: 'AWAITING_PAYMENT' }), {
          status: 200,
        })
      );
    const store = makeStore({ fetchImpl });
    const session = await store.signIn(
      loginApi(successfulLogin(new Date(Date.now() + 120_000).toISOString())),
      {
        email: 'owner@example.com',
        secret: 'primary-secret',
      }
    );
    const { url, init } = getRequest();
    const request = store.authenticatedRequest(url, init);
    const failure = expect(request).rejects.toMatchObject({
      code: 'REQUEST_FAILED',
    });

    await vi.advanceTimersByTimeAsync(accountCheckoutOwnerTimeoutMs);
    await failure;
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    expect(store.getSession()).toEqual(session);

    const lateUnauthorized = new Response('private auth details', {
      status: 401,
    });
    const cancelLateBody = vi.spyOn(lateUnauthorized.body!, 'cancel');
    pending.resolve(lateUnauthorized);
    await Promise.resolve();
    await Promise.resolve();
    expect(cancelLateBody).toHaveBeenCalledOnce();

    const recovered = await store.authenticatedRequest(url, init);
    expect(await recovered.json()).toEqual({ state: 'AWAITING_PAYMENT' });
    expect(fetchImpl).toHaveBeenCalledTimes(2);
    expect(store.getSession()).toEqual(session);
  });

  it('times out a stalled owner response body and cancels its reader', async () => {
    vi.useFakeTimers();
    const cancel = vi.fn();
    const response = new Response(
      new ReadableStream({
        start(controller) {
          controller.enqueue(new TextEncoder().encode('{"state":'));
        },
        cancel,
      }),
      { status: 200 }
    );
    const fetchImpl = vi.fn<typeof fetch>().mockResolvedValue(response);
    const store = makeStore({ fetchImpl });
    const session = await store.signIn(
      loginApi(successfulLogin(new Date(Date.now() + 120_000).toISOString())),
      {
        email: 'owner@example.com',
        secret: 'primary-secret',
      }
    );
    const { url, init } = getRequest();
    const request = store.authenticatedRequest(url, init);
    const failure = expect(request).rejects.toMatchObject({
      code: 'REQUEST_FAILED',
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(response.body?.locked).toBe(true);

    await vi.advanceTimersByTimeAsync(accountCheckoutOwnerTimeoutMs);
    await failure;
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    expect(cancel).toHaveBeenCalledOnce();
    expect(store.getSession()).toEqual(session);
  });

  it.each([false, true])(
    'rechecks session expiry on an owner body read failure (expired: %s)',
    async (expired) => {
      const now = Date.now();
      let observed = now;
      const reader = deferred<ReadableStreamDefaultController>();
      const response = new Response(
        new ReadableStream({
          start(controller) {
            reader.resolve(controller);
          },
        }),
        { status: 200 }
      );
      const store = makeStore({
        fetchImpl: vi.fn<typeof fetch>().mockResolvedValue(response),
        now: () => observed,
      });
      const session = await store.signIn(
        loginApi(successfulLogin(new Date(now + 60_000).toISOString())),
        {
          email: 'owner@example.com',
          secret: 'fixture',
        }
      );
      const changed = vi.fn();
      const unsubscribe = store.subscribe(changed);
      try {
        const { url, init } = getRequest();
        const request = store.authenticatedRequest(url, init);
        const failure = expect(request).rejects.toMatchObject({
          // This request detected expiry and retains that reason during cleanup.
          code: expired ? 'SESSION_EXPIRED' : 'REQUEST_FAILED',
        });
        await vi.waitFor(() => expect(response.body?.locked).toBe(true));
        if (expired) observed += 60_000;
        (await reader.promise).error(new Error('synthetic body read failure'));
        await failure;
        expect(changed).toHaveBeenCalledTimes(expired ? 1 : 0);
        expect(store.getSession()).toEqual(expired ? null : session);
      } finally {
        unsubscribe();
      }
    }
  );

  it('keeps a payment write open through a supported slow Gateway response', async () => {
    vi.useFakeTimers();
    const pending = deferred<Response>();
    const fetchImpl = vi.fn<typeof fetch>().mockReturnValue(pending.promise);
    const store = makeStore({ fetchImpl });
    await store.signIn(
      loginApi(successfulLogin(new Date(Date.now() + 200_000).toISOString())),
      { email: 'owner@example.com', secret: 'primary-secret' }
    );
    const url = new URL(
      `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/confirm`,
      origin
    );
    const request = store.authenticatedRequest(url, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ acceptCharge: true }),
    });
    await vi.advanceTimersByTimeAsync(92_000);
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(false);
    pending.resolve(
      new Response(
        JSON.stringify({
          status: 'requires_action',
          clientSecret: 'ordinary fixture',
        }),
        { status: 200 }
      )
    );
    expect(await (await request).json()).toMatchObject({
      status: 'requires_action',
    });
    expect(fetchImpl).toHaveBeenCalledOnce();
  });

  it('does not retry a timed-out payment write or deliver its late success', async () => {
    vi.useFakeTimers();
    const pending = deferred<Response>();
    const fetchImpl = vi.fn<typeof fetch>().mockReturnValue(pending.promise);
    const store = makeStore({ fetchImpl });
    const session = await store.signIn(
      loginApi(
        successfulLogin(new Date(Date.now() + 5 * 60_000).toISOString())
      ),
      {
        email: 'owner@example.com',
        secret: 'primary-secret',
      }
    );
    const url = new URL(
      `/api/account/billing/hosting/subscriptions/${subscriptionId}/first-invoice/confirm`,
      origin
    );
    const request = store.authenticatedRequest(url, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ acceptCharge: true }),
    });
    const failure = expect(request).rejects.toMatchObject({
      code: 'REQUEST_FAILED',
    });

    await vi.advanceTimersByTimeAsync(accountCheckoutPaymentTimeoutMs);
    await failure;
    expect(fetchImpl).toHaveBeenCalledOnce();
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    expect(store.getSession()).toEqual(session);

    const lateSuccess = new Response(JSON.stringify({ status: 'succeeded' }), {
      status: 200,
    });
    const cancelLateBody = vi.spyOn(lateSuccess.body!, 'cancel');
    pending.resolve(lateSuccess);
    await Promise.resolve();
    await Promise.resolve();
    expect(cancelLateBody).toHaveBeenCalledOnce();
    expect(fetchImpl).toHaveBeenCalledOnce();
    expect(store.getSession()).toEqual(session);
  });

  it('denies a stale owner response after sign-out even if fetch ignores abort', async () => {
    const pending = deferred<Response>();
    const fetchImpl = vi.fn<typeof fetch>().mockReturnValue(pending.promise);
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const { url, init } = getRequest();
    const request = store.authenticatedRequest(url, init);
    await Promise.resolve();
    expect(fetchImpl).toHaveBeenCalledOnce();

    store.signOut();
    await expect(request).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    pending.resolve(
      new Response(JSON.stringify({ state: 'COMMITTED' }), { status: 200 })
    );
    await Promise.resolve();
    expect(store.getSession()).toBeNull();
  });

  it('aborts and denies old owner work when a signed-in identity is replaced', async () => {
    const pending = deferred<Response>();
    const fetchImpl = vi.fn<typeof fetch>().mockReturnValue(pending.promise);
    const clearQueryCache = vi.fn();
    const store = makeStore({ fetchImpl, clearQueryCache });
    await store.signIn(loginApi(), {
      email: 'first@example.com',
      secret: 'first-secret',
    });
    const oldSession = store.getSession();
    const { url, init } = getRequest();
    const request = store.authenticatedRequest(url, init);
    expect(fetchImpl).toHaveBeenCalledOnce();

    const nextSession = await store.signIn(
      loginApi({
        accountId,
        authToken: 'next.header.signature',
        expiresAt: new Date(Date.now() + 60_000).toISOString(),
      }),
      { email: 'second@example.com', secret: 'second-secret' }
    );
    await expect(request).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
    expect(fetchImpl.mock.calls[0][1]?.signal?.aborted).toBe(true);
    pending.resolve(
      new Response(JSON.stringify({ state: 'COMMITTED' }), { status: 200 })
    );

    await Promise.resolve();
    expect(oldSession?.identity).not.toBe(nextSession.identity);
    expect(store.getSession()?.identity).toBe(nextSession.identity);
    expect(clearQueryCache.mock.calls.length).toBeGreaterThanOrEqual(3);
  });

  it('blocks an implicit replacement, then denies a late login response after Start over', async () => {
    const earlier = deferred<ReturnType<typeof successfulLogin>>();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockReturnValueOnce(earlier.promise)
      .mockResolvedValueOnce(successfulLogin());
    const store = makeStore();
    const api: AccountControlUiApi = { login };

    const first = store
      .signIn(api, { email: 'first@example.com', secret: 'first-secret' })
      .catch((error: unknown) => error);
    await expect(
      store.signIn(api, {
        email: 'second@example.com',
        secret: 'second-secret',
      })
    ).rejects.toMatchObject({ code: 'LOGIN_PENDING' });
    expect(login).toHaveBeenCalledOnce();
    store.discardLoginRecovery();
    const second = await store.signIn(api, {
      email: 'second@example.com',
      secret: 'second-secret',
    });
    earlier.resolve(successfulLogin());

    expect(await first).toMatchObject({ code: 'SESSION_REPLACED' });
    expect(store.getSession()?.identity).toBe(second.identity);
    expect(login).toHaveBeenCalledTimes(2);
    expect(login.mock.calls[0][0].requestId).not.toBe(
      login.mock.calls[1][0].requestId
    );
  });

  it.each([401, 409])(
    'reports retry expiry after the original deadline even with status %s',
    async (status) => {
      let elapsed = 0;
      let wall = Date.now();
      const store = makeStore({ now: () => wall, monotonicNow: () => elapsed });
      const retryReply = deferred<void>();
      const login = vi
        .fn<AccountControlUiApi['login']>()
        .mockRejectedValueOnce(new AccountControlUiApiError(0))
        .mockImplementationOnce(async () => {
          await retryReply.promise;
          throw new AccountControlUiApiError(status);
        })
        .mockImplementation(async () =>
          successfulLogin(new Date(wall + 60_000).toISOString())
        );
      const email = 'owner@example.com';
      const submit = () => store.signIn({ login }, { email, secret: '012345' });
      await expect(submit()).rejects.toMatchObject({ status: 0 });
      wall += 600_000;
      elapsed = 58_999;
      expect(store.canRetrySignIn(email)).toBe(true);
      const retry = submit();
      const refused = expect(retry).rejects.toMatchObject({
        code: 'LOGIN_RECOVERY_EXPIRED',
      });
      elapsed = 59_001;
      retryReply.resolve(undefined);
      await refused;
      expect(login.mock.calls[1][0].requestId).toBe(
        login.mock.calls[0][0].requestId
      );
      expect(login.mock.calls[1][0].callerContextId).toBe(
        login.mock.calls[0][0].callerContextId
      );
      expect(store.canRetrySignIn(email)).toBe(false);
      await submit();
      expect(login.mock.calls[2][0].requestId).not.toBe(
        login.mock.calls[0][0].requestId
      );
    }
  );

  it('expires uncertain IDs at the original submission bound despite a second lost reply', async () => {
    vi.useFakeTimers();
    const store = makeStore({ monotonicNow: () => Date.now() });
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValue(new AccountControlUiApiError(0));
    const sent: AccountControlUiLoginRequest[] = [];
    const api = {
      login: (request: AccountControlUiLoginRequest, signal?: AbortSignal) => {
        sent.push({ ...request });
        return login(request, signal);
      },
    };
    const email = 'owner@example.com';
    const submit = () => store.signIn(api, { email, secret: '012345' });

    await expect(submit()).rejects.toMatchObject({ status: 0 });
    vi.advanceTimersByTime(58_999);
    await expect(submit()).rejects.toMatchObject({ status: 0 });
    expect(sent[1]).toEqual(sent[0]);
    expect(sent[1].secret).toBe('012345');
    expect(login.mock.calls.every(([request]) => request.secret === '')).toBe(
      true
    );

    vi.advanceTimersByTime(1);
    expect(store.canRetrySignIn(email)).toBe(false);
    await expect(submit()).rejects.toMatchObject({ status: 0 });
    expect(login.mock.calls[2][0].requestId).not.toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[2][0].callerContextId).not.toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it.each([
    'email submission change',
    'sign-out',
    'start over',
    'definitive rejection',
  ])('drops the uncertain original after %s', async (invalidation) => {
    const store = makeStore();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockResolvedValue(successfulLogin());
    const sent: AccountControlUiLoginRequest[] = [];
    const api = {
      login: (request: AccountControlUiLoginRequest, signal?: AbortSignal) => {
        sent.push({ ...request });
        return login(request, signal);
      },
    };
    const email = 'owner@example.com';
    const submit = () => store.signIn(api, { email, secret: '012345' });

    await expect(submit()).rejects.toMatchObject({ status: 0 });
    expect(store.canRetrySignIn(email)).toBe(true);
    if (invalidation === 'email submission change') {
      store.discardLoginRecoveryIfEmailChanged('other@example.com');
    } else if (invalidation === 'sign-out') {
      store.signOut();
    } else if (invalidation === 'start over') {
      store.discardLoginRecovery();
    } else {
      login.mockRejectedValueOnce(new AccountControlUiApiError(401));
      await expect(submit()).rejects.toMatchObject({ status: 401 });
      expect(sent[1]).toEqual(sent[0]);
      expect(sent[1].secret).toBe('012345');
      expect(login.mock.calls.every(([request]) => request.secret === '')).toBe(
        true
      );
    }

    expect(store.canRetrySignIn(email)).toBe(false);
    await submit();
    const fresh = login.mock.lastCall![0];
    expect(fresh.requestId).not.toBe(login.mock.calls[0][0].requestId);
    expect(fresh.callerContextId).not.toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it('does not dispatch the exact retry if recovery expires while notifying subscribers', async () => {
    let elapsed = 0;
    const store = makeStore({ monotonicNow: () => elapsed });
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0));
    const credentials = { email: 'owner@example.com', secret: 'fixture' };
    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      status: 0,
    });
    elapsed = 58_999;
    const id = store.getLoginRecoveryRequestId(credentials.email);
    expect(id).not.toBeNull();
    const unsubscribe = store.subscribe(() => {
      if (store.isLoginRecoveryPending()) elapsed = 59_000;
    });
    try {
      await expect(
        store.signIn({ login }, credentials, id)
      ).rejects.toMatchObject({ code: 'LOGIN_RECOVERY_EXPIRED' });
      expect(login).toHaveBeenCalledOnce();
      expect(store.isLoginPending()).toBe(false);
      expect(store.hasExpiredLoginRecovery(credentials.email)).toBe(true);
    } finally {
      unsubscribe();
    }
  });

  it('keeps the original recovery identity and refuses another form submit during a pending retry', async () => {
    const store = makeStore();
    const retryReply = deferred<ReturnType<typeof successfulLogin>>();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockReturnValueOnce(retryReply.promise);
    const credentials = { email: 'owner@example.com', secret: 'fixture' };
    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      status: 0,
    });
    const id = store.getLoginRecoveryRequestId(credentials.email);
    const retry = store.signIn({ login }, credentials, id);
    expect(store.isLoginRecoveryPending()).toBe(true);
    expect(store.getLoginRecoveryRequestId(credentials.email)).toBe(id);
    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      code: 'LOGIN_PENDING',
    });
    expect(login).toHaveBeenCalledTimes(2);
    expect(login.mock.calls[1][0].requestId).toBe(id);
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
    store.discardLoginRecovery();
    retryReply.resolve(successfulLogin());
    await expect(retry).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
    expect(store.isLoginRecoveryPending()).toBe(false);
    expect(store.getSession()).toBeNull();
  });

  it('honors a subscriber sign-out during login recovery replacement', async () => {
    const store = makeStore();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0));
    const credentials = { email: 'owner@example.com', secret: 'fixture' };

    await expect(store.signIn({ login }, credentials)).rejects.toMatchObject({
      status: 0,
    });
    const unsubscribe = store.subscribe(() => {
      if (store.isLoginRecoveryPending()) store.signOut();
    });
    try {
      await expect(
        store.signIn(
          { login },
          credentials,
          store.getLoginRecoveryRequestId(credentials.email)
        )
      ).rejects.toMatchObject({ code: 'SESSION_REPLACED' });
      expect(login).toHaveBeenCalledOnce();
    } finally {
      unsubscribe();
    }
  });

  it('retains an uncertain exact sign-in after a retry conflict, but not indefinitely', async () => {
    vi.useFakeTimers();
    const store = makeStore({ monotonicNow: () => Date.now() });
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockRejectedValueOnce(new AccountControlUiApiError(409))
      .mockImplementation(async () => successfulLogin());
    const api = { login };
    const email = 'owner@example.com';
    const submit = () => store.signIn(api, { email, secret: '012345' });

    await expect(submit()).rejects.toMatchObject({ status: 0 });
    vi.advanceTimersByTime(58_999);
    await expect(submit()).rejects.toMatchObject({ status: 409 });
    expect(store.canRetrySignIn(email)).toBe(true);
    expect(login.mock.calls[1][0].requestId).toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
    expect(login.mock.calls[1][0].secret).toBe('');

    vi.advanceTimersByTime(1);
    expect(store.canRetrySignIn(email)).toBe(false);
    expect(store.hasExpiredLoginRecovery()).toBe(true);
    expect(store.hasExpiredLoginRecovery('OWNER@example.com')).toBe(true);
    expect(store.hasExpiredLoginRecovery('other@example.com')).toBe(false);
    await submit();
    expect(store.hasExpiredLoginRecovery()).toBe(false);
    expect(login.mock.calls[2][0].requestId).not.toBe(
      login.mock.calls[0][0].requestId
    );
  });

  it('keeps the exact login recovery when only the email spelling changes', async () => {
    const store = makeStore();
    const login = vi
      .fn<AccountControlUiApi['login']>()
      .mockRejectedValueOnce(new AccountControlUiApiError(0))
      .mockImplementation(async () => successfulLogin());
    await expect(
      store.signIn({ login }, { email: 'owner@example.com', secret: '012345' })
    ).rejects.toMatchObject({ status: 0 });
    store.discardLoginRecoveryIfEmailChanged(' OWNER@example.com ');
    expect(store.canRetrySignIn('OWNER@example.com')).toBe(true);
    await store.signIn(
      { login },
      { email: 'OWNER@example.com', secret: '012345' }
    );
    expect(login.mock.calls[1][0].requestId).toBe(
      login.mock.calls[0][0].requestId
    );
    expect(login.mock.calls[1][0].callerContextId).toBe(
      login.mock.calls[0][0].callerContextId
    );
  });

  it.each([false, true])(
    'preserves a JSON parse failure unless the session expires (expired: %s)',
    async (expired) => {
      const now = Date.now();
      let observed = now;
      const store = makeStore({
        fetchImpl: vi.fn<typeof fetch>().mockResolvedValue(new Response('{')),
        now: () => observed,
      });
      await store.signIn(
        loginApi(successfulLogin(new Date(now + 60_000).toISOString())),
        { email: 'owner@example.com', secret: 'fixture' }
      );
      const changed = vi.fn();
      const unsubscribe = store.subscribe(changed);
      try {
        const { url, init } = getRequest();
        const response = await store.authenticatedRequest(url, init);
        const parsing = response.json();
        if (expired) observed += 60_000;
        if (expired) {
          await expect(parsing).rejects.toMatchObject({
            code: 'SESSION_EXPIRED',
          });
        } else {
          await expect(parsing).rejects.toBeInstanceOf(SyntaxError);
        }
        expect(changed).toHaveBeenCalledTimes(expired ? 1 : 0);
      } finally {
        unsubscribe();
      }
    }
  );

  it('honors caller cancellation while a buffered JSON read settles', async () => {
    const store = makeStore({
      fetchImpl: vi.fn<typeof fetch>().mockResolvedValue(new Response('{}')),
    });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'fixture',
    });
    const { url, init } = getRequest();
    const caller = new AbortController();
    const response = await store.authenticatedRequest(url, {
      ...init,
      signal: caller.signal,
    });
    const parsing = response.json();
    caller.abort();
    await expect(parsing).rejects.toMatchObject({ code: 'REQUEST_CANCELLED' });
    expect(store.getSession()).not.toBeNull();
  });

  it('rejects a buffered success body if the session changes before JSON is consumed', async () => {
    const fetchImpl = vi.fn<typeof fetch>().mockImplementation(
      async () =>
        new Response(JSON.stringify({ state: 'AWAITING_PAYMENT' }), {
          status: 200,
        })
    );
    const store = makeStore({ fetchImpl });
    await store.signIn(loginApi(), {
      email: 'owner@example.com',
      secret: 'primary-secret',
    });
    const { url, init } = getRequest();
    const current = await store.authenticatedRequest(url, init);
    await expect(current.json()).resolves.toEqual({
      state: 'AWAITING_PAYMENT',
    });
    const response = await store.authenticatedRequest(url, init);
    expect(Object.keys(response).sort()).toEqual(['json', 'ok', 'status']);
    store.signOut();
    await expect(response.json()).rejects.toMatchObject({
      code: 'SESSION_REPLACED',
    });
  });
});
