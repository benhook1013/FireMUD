import {
  AccountControlUiApiError,
  maxControlUiSessionLifetimeMs,
  type AccountControlUiApi,
  type AccountControlUiLoginRequest,
  type AccountControlUiLoginResult,
} from '../api/accountControlUi';
import {
  registerGuardedAuthenticationErrorCode,
  type ControlUiOwnerResponse,
} from '../api/hostingFirstInvoice';

// Gateway caps total owner exchanges at 60 s including connection setup.
// Leave a small delivery allowance; public sign-in has its own deadline.
// Gateway allows 30 s for admission, 5 s for a POST body and up to 60 s
// for the Account exchange. Allow another 5 s for browser delivery.
export const accountCheckoutOwnerTimeoutMs = 100_000;
export const accountCheckoutPaymentTimeoutMs = 100_000;

export interface ControlUiSessionView {
  readonly identity: string;
  readonly accountId: string;
  readonly expiresAt: string;
}

export interface ControlUiCredentials {
  email: string;
  secret: string;
}

export type ControlUiSessionErrorCode =
  | 'SESSION_REQUIRED'
  | 'SESSION_EXPIRED'
  | 'SESSION_REPLACED'
  | 'AUTH_REJECTED'
  | 'LOGIN_RECOVERY_EXPIRED'
  | 'LOGIN_PENDING'
  | 'REQUEST_CANCELLED'
  | 'REQUEST_FAILED'
  | 'INVALID_RESPONSE';

export class ControlUiSessionError extends Error {
  readonly code: ControlUiSessionErrorCode;

  constructor(code: ControlUiSessionErrorCode) {
    super('The account session is unavailable.');
    this.name = 'ControlUiSessionError';
    this.code = code;
  }
}

export interface ControlUiSessionOptions {
  origin: () => string;
  fetchImpl?: typeof fetch;
  now?: () => number;
  monotonicNow?: () => number;
  idFactory?: () => string;
  clearQueryCache?: () => void;
}

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const jwt = /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/;
const ownerPath =
  /^\/api\/account\/billing\/hosting\/subscriptions\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/first-invoice(?:\/(reauthenticate|confirm|renew))?$/i;
const maxOwnerRequestBytes = 16 * 1024;
const maxOwnerResponseBytes = 64 * 1024;
// Account rounds issuance down to whole seconds before adding 60 seconds.
const loginRecoveryWindowMs = 59_000;
// The Account bearer lasts 300 seconds from a whole-second issuance instant.
const maximumElapsedSessionMs = 299_000;

type LoginRecovery = Pick<
  AccountControlUiLoginRequest,
  'requestId' | 'callerContextId' | 'email'
> & { expiresAt: number; startedAt: number; refusal?: 408 | 409 | 429 };

function secureOrigin(value: string): URL {
  let parsed: URL;
  try {
    parsed = new URL(value);
  } catch {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  if (
    parsed.protocol !== 'https:' ||
    parsed.username ||
    parsed.password ||
    parsed.pathname !== '/' ||
    parsed.search ||
    parsed.hash
  ) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  return parsed;
}

function checkedLoginResult(
  result: AccountControlUiLoginResult,
  now: number
): number {
  if (
    typeof result.accountId !== 'string' ||
    !uuid.test(result.accountId) ||
    typeof result.authToken !== 'string' ||
    result.authToken.length > 16_384 ||
    !jwt.test(result.authToken) ||
    typeof result.expiresAt !== 'string'
  ) {
    throw new ControlUiSessionError('INVALID_RESPONSE');
  }
  const expiry = Date.parse(result.expiresAt);
  if (
    !Number.isFinite(expiry) ||
    expiry <= now ||
    expiry - now > maxControlUiSessionLifetimeMs
  ) {
    throw new ControlUiSessionError('INVALID_RESPONSE');
  }
  return expiry;
}

function makeUuid(): string {
  if (!globalThis.crypto?.randomUUID) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  return globalThis.crypto.randomUUID();
}

async function readBoundedBytes(
  response: Response,
  signal: AbortSignal
): Promise<Uint8Array> {
  if (!response.body) return new Uint8Array();
  const reader = response.body.getReader();
  const discard = () => {
    void reader.cancel().catch(() => {});
  };
  signal.addEventListener('abort', discard, { once: true });
  const chunks: Uint8Array[] = [];
  let size = 0;
  try {
    for (;;) {
      if (signal.aborted) throw new ControlUiSessionError('REQUEST_CANCELLED');
      const { done, value } = await reader.read();
      if (signal.aborted) throw new ControlUiSessionError('REQUEST_CANCELLED');
      if (done) break;
      size += value.byteLength;
      if (size > maxOwnerResponseBytes) {
        discard();
        throw new ControlUiSessionError('REQUEST_FAILED');
      }
      chunks.push(value);
    }
  } catch {
    discard();
    throw new ControlUiSessionError('REQUEST_FAILED');
  } finally {
    signal.removeEventListener('abort', discard);
    reader.releaseLock();
  }
  const bytes = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return bytes;
}

function discardResponse(response: Response): void {
  void response.body?.cancel().catch(() => {});
}

function validateOwnerRequest(
  url: URL,
  init: RequestInit,
  origin: URL
): string {
  if (
    url.protocol !== 'https:' ||
    url.origin !== origin.origin ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  ) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  const match = ownerPath.exec(url.pathname);
  if (!match) throw new ControlUiSessionError('REQUEST_FAILED');
  const expectedMethod = match[2] ? 'POST' : 'GET';
  const method = (init.method ?? 'GET').toUpperCase();
  if (method !== expectedMethod)
    throw new ControlUiSessionError('REQUEST_FAILED');
  if (method === 'GET' && init.body != null) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  if (
    method === 'POST' &&
    (typeof init.body !== 'string' ||
      init.body.length > maxOwnerRequestBytes ||
      new TextEncoder().encode(init.body).byteLength > maxOwnerRequestBytes)
  ) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }

  let headers: Headers;
  try {
    headers = new Headers(init.headers);
  } catch {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  if (headers.has('authorization')) {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  for (const [name, value] of headers.entries()) {
    if (
      name.toLowerCase() !== 'accept' &&
      name.toLowerCase() !== 'content-type'
    ) {
      throw new ControlUiSessionError('REQUEST_FAILED');
    }
    if (
      name.toLowerCase() === 'content-type' &&
      value.toLowerCase() !== 'application/json'
    ) {
      throw new ControlUiSessionError('REQUEST_FAILED');
    }
  }
  if (method === 'POST' && headers.get('content-type') !== 'application/json') {
    throw new ControlUiSessionError('REQUEST_FAILED');
  }
  return method;
}

function guardedJsonResponse(
  status: number,
  bytes: Uint8Array,
  assertCurrent: () => void,
  callerSignal?: AbortSignal | null
): ControlUiOwnerResponse {
  // The body and alternate body readers never cross the session boundary.
  const body = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(body).set(bytes);
  const response = new Response(body);
  const assertReadable = () => {
    assertCurrent();
    if (callerSignal?.aborted) {
      throw new ControlUiSessionError('REQUEST_CANCELLED');
    }
  };
  return Object.freeze({
    status,
    ok: status >= 200 && status < 300,
    json: async () => {
      assertReadable();
      try {
        return await response.json();
      } finally {
        assertReadable();
      }
    },
  });
}

/**
 * Memory-only owner for the current Account control-ui token. It is intentionally
 * narrower than a general API client: only the exact first-invoice owner paths
 * can receive the bearer, and local sign-out makes no server revocation claim.
 */
function accountEmailKey(email: string): string {
  // Account uses Java String.trim() before root-locale case normalization.
  let first = 0;
  let last = email.length;
  while (first < last && email.charCodeAt(first) <= 0x20) first++;
  while (last > first && email.charCodeAt(last - 1) <= 0x20) last--;
  return email.slice(first, last).toLowerCase();
}

type SessionEndReason = 'expired' | 'rejected' | null;

export class ControlUiSessionStore {
  private readonly listeners = new Set<() => void>();
  private readonly requests = new Set<AbortController>();
  private readonly origin: () => string;
  private readonly fetchImpl: typeof fetch;
  private readonly now: () => number;
  private readonly monotonicNow: () => number;
  private readonly idFactory: () => string;
  private readonly clearQueryCache?: () => void;
  private snapshot: ControlUiSessionView | null = null;
  private expiredIdentity: string | null = null;
  private queuedExpiry: { identity: string; revision: number } | null = null;
  private bearer: string | null = null;
  private revision = 0;
  private loginController: AbortController | null = null;
  private sessionEndReason: SessionEndReason = null;
  private signInFailure: 'denied' | 'unavailable' | null = null;
  private loginRecovery: LoginRecovery | null = null;
  private pendingLoginRecovery: LoginRecovery | null = null;
  private expiredLoginRecoveryEmailKey: string | null = null;
  private loginRecoveryTimer: ReturnType<typeof setTimeout> | null = null;
  private monotonicExpiry = 0;
  private expiryTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(options: ControlUiSessionOptions) {
    this.origin = options.origin;
    this.fetchImpl = options.fetchImpl ?? fetch;
    this.now = options.now ?? Date.now;
    this.monotonicNow = options.monotonicNow ?? (() => performance.now());
    this.idFactory = options.idFactory ?? makeUuid;
    this.clearQueryCache = options.clearQueryCache;
  }

  readonly getSession = (): ControlUiSessionView | null => {
    const session = this.snapshot;
    if (session && this.hasObservedExpiry(session)) {
      this.queueObservedExpiry(session.identity);
      return null;
    }
    return session;
  };

  readonly getSessionEndReason = (): SessionEndReason => {
    const session = this.snapshot;
    if (session && this.hasObservedExpiry(session)) {
      this.queueObservedExpiry(session.identity);
      return 'expired';
    }
    return this.sessionEndReason;
  };

  private queueObservedExpiry(identity: string): void {
    const revision = this.revision;
    if (
      this.queuedExpiry?.identity === identity &&
      this.queuedExpiry.revision === revision
    )
      return;
    const expiry = { identity, revision };
    this.queuedExpiry = expiry;
    // External-store getters may run while React renders. Publish separately.
    queueMicrotask(() => {
      if (this.queuedExpiry !== expiry) return;
      this.queuedExpiry = null;
      this.clearIfCurrent(identity, revision, 'expired');
    });
  }

  readonly hasRejectedSession = (): boolean =>
    this.getSessionEndReason() === 'rejected';

  readonly getGatewayOrigin = (): string => secureOrigin(this.origin()).origin;

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  readonly authenticatedRequest = async (
    input: URL,
    init: RequestInit
  ): Promise<ControlUiOwnerResponse> => {
    let target: URL;
    let origin: URL;
    let method: string;
    try {
      origin = secureOrigin(this.origin());
      target = new URL(input.href);
      method = validateOwnerRequest(target, init, origin);
    } catch (error) {
      if (error instanceof ControlUiSessionError) throw error;
      throw new ControlUiSessionError('REQUEST_FAILED');
    }

    const session = this.requireCurrentSession();
    const revision = this.revision;
    const bearer = this.bearer;
    if (!bearer) throw new ControlUiSessionError('SESSION_REQUIRED');

    const controller = new AbortController();
    const externalSignal = init.signal;
    let deadlineExpired = false;
    const cancelFromCaller = () => controller.abort();
    if (externalSignal?.aborted) controller.abort();
    else
      externalSignal?.addEventListener('abort', cancelFromCaller, {
        once: true,
      });
    this.requests.add(controller);

    const isCurrent = () =>
      this.revision === revision &&
      this.snapshot?.identity === session.identity &&
      this.bearer === bearer &&
      !this.hasObservedExpiry(session);
    let detectedSessionExpiry = false;
    const assertCurrent = () => {
      if (detectedSessionExpiry)
        throw new ControlUiSessionError('SESSION_EXPIRED');
      if (
        this.revision === revision &&
        this.snapshot?.identity === session.identity &&
        this.bearer === bearer &&
        this.hasObservedExpiry(session)
      ) {
        detectedSessionExpiry = true;
        this.clearIfCurrent(session.identity, revision, 'expired');
        throw new ControlUiSessionError('SESSION_EXPIRED');
      }
      if (!isCurrent()) throw new ControlUiSessionError('SESSION_REPLACED');
    };

    const paymentWrite =
      method === 'POST' && /\/(confirm|renew)$/i.test(target.pathname);
    const timeout = paymentWrite
      ? accountCheckoutPaymentTimeoutMs
      : accountCheckoutOwnerTimeoutMs;
    const deadline = performance.now() + timeout;
    const deadlineTimer = setTimeout(() => {
      deadlineExpired = true;
      controller.abort();
    }, timeout);
    const assertWithinDeadline = () => {
      if (performance.now() >= deadline) {
        deadlineExpired = true;
        controller.abort();
      }
      if (controller.signal.aborted) {
        assertCurrent();
        throw new ControlUiSessionError(
          deadlineExpired ? 'REQUEST_FAILED' : 'REQUEST_CANCELLED'
        );
      }
    };
    try {
      assertCurrent();
      assertWithinDeadline();

      const interrupted = new Promise<never>((_, reject) => {
        controller.signal.addEventListener(
          'abort',
          () => {
            try {
              assertWithinDeadline();
            } catch (error) {
              reject(error);
            }
          },
          { once: true }
        );
      });

      const headers = new Headers(init.headers);
      headers.set('Authorization', `Bearer ${bearer}`);
      const receive = async (): Promise<ControlUiOwnerResponse> => {
        let response: Response;
        try {
          response = await this.fetchImpl(target, {
            method,
            headers,
            ...(init.body !== undefined ? { body: init.body } : {}),
            cache: 'no-store',
            credentials: 'omit',
            redirect: 'error',
            referrerPolicy: 'no-referrer',
            mode: 'same-origin',
            signal: controller.signal,
          });
        } catch {
          assertCurrent();
          assertWithinDeadline();
          throw new ControlUiSessionError('REQUEST_FAILED');
        }

        try {
          assertCurrent();
          assertWithinDeadline();
        } catch (error) {
          discardResponse(response);
          throw error;
        }
        if (
          response.status === 401 &&
          target.pathname.endsWith('/reauthenticate')
        ) {
          let bytes: Uint8Array;
          try {
            bytes = await readBoundedBytes(response, controller.signal);
          } catch {
            assertCurrent();
            assertWithinDeadline();
            throw new ControlUiSessionError('REQUEST_FAILED');
          }
          assertCurrent();
          assertWithinDeadline();
          const boundedResponse = guardedJsonResponse(
            response.status,
            bytes,
            assertCurrent
          );
          let body: { code?: unknown; error?: { code?: unknown } } | null =
            null;
          if (bytes.byteLength > 0) {
            try {
              body = JSON.parse(
                new TextDecoder('utf-8', { fatal: true }).decode(bytes)
              );
            } catch {
              assertCurrent();
              assertWithinDeadline();
              throw new ControlUiSessionError('REQUEST_FAILED');
            }
          }
          const credentialCode = body?.error?.code;
          assertCurrent();
          assertWithinDeadline();
          if (
            credentialCode === 'AUTH_INVALID_CREDENTIALS' ||
            credentialCode === 'INVALID_CREDENTIALS'
          ) {
            registerGuardedAuthenticationErrorCode(boundedResponse, () => {
              assertCurrent();
              return credentialCode;
            });
            return boundedResponse;
          }
          if (bytes.byteLength > 0 && body?.code !== 'AUTH_SESSION_REVOKED') {
            throw new ControlUiSessionError('REQUEST_FAILED');
          }
          this.requests.delete(controller);
          this.clearIfCurrent(session.identity, revision, 'rejected');
          throw new ControlUiSessionError('AUTH_REJECTED');
        }
        if (response.status === 401 || response.status === 403) {
          discardResponse(response);
          this.requests.delete(controller);
          this.clearIfCurrent(session.identity, revision, 'rejected');
          throw new ControlUiSessionError('AUTH_REJECTED');
        }
        if (!response.ok) {
          discardResponse(response);
          return guardedJsonResponse(
            response.status,
            new Uint8Array(),
            assertCurrent
          );
        }
        if (response.status !== 200) {
          discardResponse(response);
          throw new ControlUiSessionError('REQUEST_FAILED');
        }

        let bytes: Uint8Array;
        try {
          bytes = await readBoundedBytes(response, controller.signal);
        } catch {
          assertCurrent();
          assertWithinDeadline();
          throw new ControlUiSessionError('REQUEST_FAILED');
        }
        assertCurrent();
        assertWithinDeadline();
        return guardedJsonResponse(
          response.status,
          bytes,
          assertCurrent,
          externalSignal
        );
      };

      return await Promise.race([interrupted, receive()]);
    } finally {
      clearTimeout(deadlineTimer);
      externalSignal?.removeEventListener('abort', cancelFromCaller);
      this.requests.delete(controller);
    }
  };

  async signIn(
    api: AccountControlUiApi,
    credentials: ControlUiCredentials,
    recoveryRequestId: string | null = null
  ): Promise<ControlUiSessionView> {
    if (this.isLoginPending()) {
      throw new ControlUiSessionError('LOGIN_PENDING');
    }
    const retry = this.canRetrySignIn(credentials.email)
      ? this.loginRecovery
      : null;
    if (recoveryRequestId !== null && retry?.requestId !== recoveryRequestId) {
      throw new ControlUiSessionError('LOGIN_RECOVERY_EXPIRED');
    }
    // Account starts its recovery window at issuance, which follows the initial submission.
    const startedAt = retry?.startedAt ?? this.monotonicNow();
    const expiresAt = retry?.expiresAt ?? startedAt + loginRecoveryWindowMs;
    const controller = new AbortController();
    const request: AccountControlUiLoginRequest = {
      requestId: retry?.requestId ?? this.idFactory(),
      callerContextId: retry?.callerContextId ?? this.idFactory(),
      email: credentials.email,
      secret: credentials.secret,
    };
    const revision = this.beginReplacement(controller, retry);

    try {
      if (
        controller.signal.aborted ||
        this.revision !== revision ||
        this.loginController !== controller
      ) {
        throw new ControlUiSessionError('SESSION_REPLACED');
      }
      if (retry !== null && this.monotonicNow() >= expiresAt)
        throw new ControlUiSessionError('LOGIN_RECOVERY_EXPIRED');
      const result = await api.login(request, controller.signal);
      if (
        controller.signal.aborted ||
        this.revision !== revision ||
        this.loginController !== controller
      ) {
        throw new ControlUiSessionError('SESSION_REPLACED');
      }

      const observedAt = this.now();
      const expiry = checkedLoginResult(result, observedAt);
      const observedElapsed = this.monotonicNow();
      const monotonicExpiry = Math.min(
        observedElapsed + (expiry - observedAt),
        startedAt + maximumElapsedSessionMs
      );
      if (monotonicExpiry <= observedElapsed)
        throw new ControlUiSessionError('INVALID_RESPONSE');
      const identity = this.idFactory();
      if (!uuid.test(identity))
        throw new ControlUiSessionError('INVALID_RESPONSE');
      const next: ControlUiSessionView = Object.freeze({
        identity,
        accountId: result.accountId,
        expiresAt: result.expiresAt,
      });
      this.snapshot = next;
      this.bearer = result.authToken;
      this.monotonicExpiry = monotonicExpiry;
      this.scheduleExpiry(next.identity, revision, expiry);
      this.loginController = null;
      this.pendingLoginRecovery = null;
      this.emitSessionChange();
      if (this.revision !== revision || this.snapshot !== next) {
        throw new ControlUiSessionError('SESSION_REPLACED');
      }
      return next;
    } catch (error) {
      if (
        controller.signal.aborted ||
        this.revision !== revision ||
        this.loginController !== controller
      ) {
        throw new ControlUiSessionError('SESSION_REPLACED');
      }
      this.loginController = null;
      this.pendingLoginRecovery = null;
      const observedFailureAt = this.monotonicNow();
      if (retry !== null && observedFailureAt >= expiresAt) {
        this.expiredLoginRecoveryEmailKey = accountEmailKey(retry.email);
        this.emitChange();
        throw new ControlUiSessionError('LOGIN_RECOVERY_EXPIRED');
      }
      const retryRefusal =
        error instanceof AccountControlUiApiError &&
        (error.status === 408 || error.status === 409 || error.status === 429)
          ? error.status
          : undefined;
      const recoverable =
        !(error instanceof AccountControlUiApiError) ||
        error.uncertain ||
        (retry !== null && retryRefusal !== undefined);
      if (recoverable && observedFailureAt < expiresAt) {
        this.loginRecovery = {
          requestId: request.requestId,
          callerContextId: request.callerContextId,
          email: request.email,
          expiresAt,
          startedAt,
          refusal: retry !== null ? retryRefusal : undefined,
        };
        this.loginRecoveryTimer = setTimeout(
          () => {
            if (!this.loginRecovery) return;
            this.expiredLoginRecoveryEmailKey = accountEmailKey(
              this.loginRecovery.email
            );
            this.clearLoginRecovery();
          },
          Math.max(0, expiresAt - this.monotonicNow())
        );
        this.emitChange();
      } else if (recoverable) {
        this.expiredLoginRecoveryEmailKey = accountEmailKey(request.email);
        this.emitChange();
        throw new ControlUiSessionError('LOGIN_RECOVERY_EXPIRED');
      } else {
        // Only a closed, sanitized result outlives the mounted form.
        this.signInFailure =
          error instanceof AccountControlUiApiError &&
          (error.status === 408 || error.status === 429)
            ? 'unavailable'
            : 'denied';
        this.emitChange();
      }
      throw error;
    } finally {
      request.secret = '';
    }
  }

  readonly getSignInFailure = () => this.signInFailure;

  clearSignInFailure(): void {
    if (this.signInFailure === null) return;
    this.signInFailure = null;
    this.emitChange();
  }

  isLoginPending = (): boolean => this.loginController !== null;

  isLoginRecoveryPending = (): boolean => this.pendingLoginRecovery !== null;

  getLoginRecoveryRequestId(email: string): string | null {
    return this.canRetrySignIn(email)
      ? ((this.pendingLoginRecovery ?? this.loginRecovery)?.requestId ?? null)
      : null;
  }

  getLoginRecoveryRefusal(email?: string): 408 | 409 | 429 | null {
    return !this.isLoginPending() && this.canRetrySignIn(email)
      ? (this.loginRecovery?.refusal ?? null)
      : null;
  }

  canRetrySignIn(email?: string): boolean {
    const recovery = this.pendingLoginRecovery ?? this.loginRecovery;
    return (
      recovery !== null &&
      (email === undefined ||
        accountEmailKey(recovery.email) === accountEmailKey(email)) &&
      this.monotonicNow() < recovery.expiresAt
    );
  }

  hasExpiredLoginRecovery(email?: string): boolean {
    const key =
      this.expiredLoginRecoveryEmailKey ??
      (this.loginRecovery && this.monotonicNow() >= this.loginRecovery.expiresAt
        ? accountEmailKey(this.loginRecovery.email)
        : null);
    return key !== null && (!email || key === accountEmailKey(email));
  }

  /** Explicitly abandon any pending or retained sign-in from this browser. */
  discardLoginRecovery(): void {
    if (this.isLoginPending()) {
      this.beginReplacement();
      return;
    }
    const hadExpiredRecovery = this.expiredLoginRecoveryEmailKey !== null;
    this.expiredLoginRecoveryEmailKey = null;
    this.clearLoginRecovery();
    if (hadExpiredRecovery) this.emitChange();
    this.clearSignInFailure();
  }

  discardLoginRecoveryIfEmailChanged(email: string): void {
    if (
      this.loginRecovery &&
      accountEmailKey(this.loginRecovery.email) !== accountEmailKey(email)
    ) {
      this.clearLoginRecovery();
    }
  }

  /** Clear only this browser's in-memory credentials; no remote logout is sent. */
  signOut(): void {
    this.beginReplacement();
  }

  private hasObservedExpiry(session: ControlUiSessionView): boolean {
    if (this.expiredIdentity === session.identity) return true;
    if (
      this.now() < Date.parse(session.expiresAt) &&
      this.monotonicNow() < this.monotonicExpiry
    )
      return false;
    this.expiredIdentity = session.identity;
    return true;
  }

  private requireCurrentSession(): ControlUiSessionView {
    if (this.snapshot && this.hasObservedExpiry(this.snapshot)) {
      const { identity } = this.snapshot;
      this.clearIfCurrent(identity, this.revision, 'expired');
      throw new ControlUiSessionError('SESSION_EXPIRED');
    }
    if (!this.snapshot || !this.bearer) {
      throw new ControlUiSessionError('SESSION_REQUIRED');
    }
    return this.snapshot;
  }

  private beginReplacement(
    nextController: AbortController | null = null,
    pendingRecovery: LoginRecovery | null = null,
    sessionEndReason: SessionEndReason = null
  ): number {
    const revision = ++this.revision;
    const hadSession = this.snapshot !== null || this.bearer !== null;
    const hadRecovery =
      this.loginRecovery !== null ||
      this.pendingLoginRecovery !== null ||
      this.expiredLoginRecoveryEmailKey !== null;
    const previousLogin = this.loginController;
    const noticeChanged =
      this.signInFailure !== null || this.sessionEndReason !== sessionEndReason;
    const previousRequests = [...this.requests];
    this.requests.clear();
    this.loginController = nextController;
    this.signInFailure = null;
    this.sessionEndReason = sessionEndReason;
    this.pendingLoginRecovery = pendingRecovery;
    this.expiredLoginRecoveryEmailKey = null;
    this.clearLoginRecovery(false);
    this.clearExpiryTimer();
    this.snapshot = null;
    this.expiredIdentity = null;
    this.monotonicExpiry = 0;
    this.bearer = null;
    // Abort and subscriptions may synchronously start a different transition.
    // Publish the complete replacement first and never adopt their revision.
    try {
      if (hadSession) this.emitSessionChange();
      else if (hadRecovery || noticeChanged || nextController || previousLogin)
        this.emitChange();
    } finally {
      previousLogin?.abort();
      for (const request of previousRequests) request.abort();
    }
    return revision;
  }

  private clearLoginRecovery(notify = true): void {
    const hadRecovery = this.loginRecovery !== null;
    if (this.loginRecoveryTimer !== null) clearTimeout(this.loginRecoveryTimer);
    this.loginRecoveryTimer = null;
    this.loginRecovery = null;
    if (notify && hadRecovery) this.emitChange();
  }

  private expireIfCurrent(identity: string, revision: number): void {
    if (this.revision !== revision || this.snapshot?.identity !== identity) {
      return;
    }
    const expiry = Date.parse(this.snapshot.expiresAt);
    if (this.hasObservedExpiry(this.snapshot))
      this.clearIfCurrent(identity, revision, 'expired');
    else this.scheduleExpiry(identity, revision, expiry);
  }

  private clearIfCurrent(
    identity: string,
    revision: number,
    sessionEndReason: SessionEndReason = null
  ): void {
    if (this.revision !== revision || this.snapshot?.identity !== identity) {
      return;
    }
    this.beginReplacement(null, null, sessionEndReason);
  }

  private scheduleExpiry(
    identity: string,
    revision: number,
    expiry: number
  ): void {
    this.clearExpiryTimer();
    this.expiryTimer = setTimeout(
      () => {
        this.expiryTimer = null;
        this.expireIfCurrent(identity, revision);
      },
      Math.max(
        0,
        Math.min(
          expiry - this.now(),
          this.monotonicExpiry - this.monotonicNow()
        )
      )
    );
  }

  private clearExpiryTimer(): void {
    if (this.expiryTimer !== null) clearTimeout(this.expiryTimer);
    this.expiryTimer = null;
  }

  private emitSessionChange(): void {
    try {
      this.clearQueryCache?.();
    } catch {
      // Cache clearing must not restore or retain the invalidated token.
    }
    this.emitChange();
  }

  private emitChange(): void {
    for (const listener of this.listeners) {
      try {
        listener();
      } catch {
        // A UI subscriber cannot strand an authority transition or its peers.
      }
    }
  }
}

export function createControlUiSessionStore(
  options: ControlUiSessionOptions
): ControlUiSessionStore {
  return new ControlUiSessionStore(options);
}
