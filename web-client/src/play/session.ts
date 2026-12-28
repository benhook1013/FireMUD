/** The Account calls that take a player from email and password to a one-use connect cookie. */

const AUTH = '/api/account/auth';
const REQUEST_TIMEOUT_MS = 20_000;
// GameplayConnectToken's maximum lifetime plus Gateway's allowed clock skew.
const COOKIE_WINDOW_MS = 30_000 + 5_000;

export interface Realm {
  tenantSlug: string;
  worldSlug: string;
  realmSlug: string;
  label: string;
}

/** A refusal by its Account code, or `UNREACHABLE` when no usable answer came back. */
export class PlayError extends Error {
  readonly code: string;

  constructor(code: string) {
    super(code);
    this.name = 'PlayError';
    this.code = code;
  }
}

interface World {
  tenantSlug: string;
  worldSlug: string;
  displayName: string;
}

interface RealmRow {
  realmSlug: string;
  displayName: string;
  connectScopeId: string;
}

interface RealmRequest {
  connectScopeId: string;
  requestId: string;
}

const RETRYABLE_JOIN = new Set([
  'UNREACHABLE',
  'AUTH_UNAVAILABLE',
  'ENTITLEMENT_UNAVAILABLE',
  'ADMISSION_POINTER_UNAVAILABLE',
]);

function sameRealm(a: Realm, b: Realm): boolean {
  return (
    a.tenantSlug === b.tenantSlug &&
    a.worldSlug === b.worldSlug &&
    a.realmSlug === b.realmSlug
  );
}

/** Holds the sign-in in memory only, until `end`. */
export class PlaySession {
  readonly #token: string;
  readonly #earliestExpiry: number;
  readonly #cookieDeadline: number;
  readonly #ended = new AbortController();
  #connectRequestId?: string;
  #pendingJoin: { realm: Realm; request: RealmRequest } | null = null;

  private constructor(token: string, sentAt: number, lifetime: number) {
    this.#token = token;
    // Account issued the sign-in between send and receipt. Stop using it at the
    // earliest possible expiry, but allow for the latest when waiting out cookies.
    this.#earliestExpiry = sentAt + lifetime;
    this.#cookieDeadline = performance.now() + lifetime + COOKIE_WINDOW_MS;
  }

  static async signIn(email: string, password: string): Promise<PlaySession> {
    const sentAt = performance.now();
    const answer = await call<{
      bootstrapToken: string;
      expiresAt: string;
      issuedAt: string;
    }>('/player-bootstrap', {
      method: 'POST',
      body: { accountIdentifier: email, secret: password },
    });
    const lifetime = Date.parse(answer.expiresAt) - Date.parse(answer.issuedAt);
    if (
      typeof answer.bootstrapToken !== 'string' ||
      !answer.bootstrapToken ||
      !Number.isFinite(lifetime) ||
      lifetime <= 0
    ) {
      throw new PlayError('UNREACHABLE');
    }
    return new PlaySession(answer.bootstrapToken, sentAt, lifetime);
  }

  /** Stops every open call and refuses new ones, so a late answer cannot replace the cookie. */
  end(): void {
    this.#pendingJoin = null;
    this.#ended.abort();
  }

  /** Stop all play calls now. Only this in-memory retry can still use the bearer. */
  beginLogout(): () => Promise<void> {
    this.end();
    const requestId = crypto.randomUUID();
    const proof = this.#connectRequestId ?? requestId;
    let bearer: string | undefined = this.#token;
    const expiresAt = this.#earliestExpiry;
    const cookieDeadline = this.#cookieDeadline;
    let attempted = false;
    let waitUntil = 0;
    let cleared = false;
    return async () => {
      // Account fences LOGIN immediately. A late cookie may take 30 s plus skew to expire.
      const deadline = AbortSignal.timeout(45_000);
      for (let attempt = 0; attempt < 21; attempt++) {
        // Expiry is a shortcut only before the first send. Even a lost reply
        // can leave a recorded logout that requires the exact retry (ADR 0031).
        if (bearer && !attempted && performance.now() >= expiresAt) {
          bearer = undefined;
          waitUntil = cookieDeadline;
        }
        let refusal: PlayError | undefined;
        if (bearer) {
          attempted = true;
          try {
            const reply = await call<{
              ended: boolean;
              expiredWithoutIntent?: boolean;
            }>('/logout', {
              method: 'POST',
              token: bearer,
              requestId,
              ended: deadline,
            });
            if (
              typeof reply.ended !== 'boolean' ||
              (reply.expiredWithoutIntent !== undefined &&
                (typeof reply.expiredWithoutIntent !== 'boolean' ||
                  (reply.expiredWithoutIntent && !reply.ended)))
            )
              throw new PlayError('UNREACHABLE');
            if (reply.ended) {
              bearer = undefined;
              // Account proved expiry, no retained intent and no still-acceptable cookie.
              // Keep the existing conservative local window as well.
              if (reply.expiredWithoutIntent) waitUntil = cookieDeadline;
            }
          } catch (error) {
            if (
              !(error instanceof PlayError) ||
              error.code !== 'LOGOUT_REFUSED'
            )
              throw error;
            // A 401 can precede Account's logout fence. Clear the cookie but
            // keep the request for retry, even after the last token expires.
            refusal = error;
          }
        }
        if (!cleared) {
          const response = await fetch('/ws/game/connect-token/revoke', {
            method: 'POST',
            credentials: 'same-origin',
            redirect: 'error',
            cache: 'no-store',
            headers: { 'X-CSRF-Token': proof },
            signal: AbortSignal.any([
              deadline,
              AbortSignal.timeout(REQUEST_TIMEOUT_MS),
            ]),
          });
          if (response.status !== 204) throw new PlayError('UNREACHABLE');
          cleared = true;
        }
        if (refusal) throw refusal;
        if (!bearer) {
          const remaining = waitUntil - performance.now();
          if (remaining > 0)
            await new Promise((resolve) => setTimeout(resolve, remaining));
          return;
        }
        if (deadline.aborted) break;
        await new Promise((resolve) => setTimeout(resolve, 2000));
      }
      throw new PlayError('UNREACHABLE');
    };
  }

  async realms(): Promise<Realm[]> {
    const worlds = await this.#call<World[]>('/bootstrap/worlds');
    const lists = await Promise.allSettled(
      worlds.map(async (world) =>
        (await this.#realmRows(world)).map((realm) => ({
          tenantSlug: world.tenantSlug,
          worldSlug: world.worldSlug,
          realmSlug: realm.realmSlug,
          label: `${world.displayName}: ${realm.displayName}`,
        }))
      )
    );
    // One closed world must not hide the others.
    const open = lists.flatMap((list) =>
      list.status === 'fulfilled' ? list.value : []
    );
    const failed = lists.find((list) => list.status === 'rejected');
    if (open.length === 0 && failed) throw failed.reason;
    return open;
  }

  /**
   * Has Account set the connect cookie. The page itself never sees the token, and other tabs can
   * replace the cookie, so the page keeps this request id to show which token is its own.
   */
  async requestConnectCookie(realm: Realm): Promise<string> {
    // A connect cookie is always a fresh, one-use request, never a JOIN retry.
    const request = await this.#freshRealmRequest(realm);
    // Remember the proof before sending. A Set-Cookie can arrive before the JSON reply.
    this.#ended.signal.throwIfAborted();
    this.#connectRequestId = request.requestId;
    await this.#call('/connect-token', request);
    return request.requestId;
  }

  /** Replay only an explicitly confirmed, still unresolved JOIN for the same target. */
  async join(realm: Realm, confirmed: boolean): Promise<void> {
    if (this.#pendingJoin && !sameRealm(this.#pendingJoin.realm, realm)) {
      this.#pendingJoin = null;
    }
    if (!this.#pendingJoin) {
      if (!confirmed) return;
      const request = await this.#freshRealmRequest(realm);
      this.#ended.signal.throwIfAborted();
      this.#pendingJoin = { realm, request };
    }
    const pending = this.#pendingJoin;
    try {
      await this.#call('/bootstrap/join', pending.request);
      this.#pendingJoin = null;
    } catch (failure) {
      // Account retains the exact PENDING operation on authority failures and lost
      // replies. An invalid/expired scope or a definitive refusal ends this attempt.
      if (failure instanceof PlayError && !RETRYABLE_JOIN.has(failure.code)) {
        this.#pendingJoin = null;
      }
      throw failure;
    }
  }

  async #freshRealmRequest(realm: Realm): Promise<RealmRequest> {
    const current = (await this.#realmRows(realm)).find(
      (row) => row.realmSlug === realm.realmSlug
    );
    if (!current) throw new PlayError('REALM_UNAVAILABLE');
    return {
      connectScopeId: current.connectScopeId,
      requestId: crypto.randomUUID(),
    };
  }

  #realmRows(world: {
    tenantSlug: string;
    worldSlug: string;
  }): Promise<RealmRow[]> {
    return this.#call(
      `/bootstrap/worlds/${encodeURIComponent(world.worldSlug)}/realms` +
        `?tenantSlug=${encodeURIComponent(world.tenantSlug)}`
    );
  }

  #call<T>(path: string, body?: unknown): Promise<T> {
    return call<T>(path, {
      method: body === undefined ? 'GET' : 'POST',
      body,
      token: this.#token,
      ended: this.#ended.signal,
    });
  }
}

async function call<T>(
  path: string,
  options: {
    method: string;
    body?: unknown;
    token?: string;
    requestId?: string;
    ended?: AbortSignal;
  }
): Promise<T> {
  let response: Response;
  let envelope: { status?: string; data?: T; error?: { code?: string } };
  try {
    response = await fetch(AUTH + path, {
      method: options.method,
      headers: {
        ...(options.body === undefined
          ? {}
          : { 'Content-Type': 'application/json' }),
        ...(options.requestId ? { 'Idempotency-Key': options.requestId } : {}),
        ...(options.token ? { Authorization: `Bearer ${options.token}` } : {}),
      },
      body:
        options.body === undefined ? undefined : JSON.stringify(options.body),
      credentials: 'same-origin',
      cache: 'no-store',
      redirect: 'error',
      signal: AbortSignal.any([
        AbortSignal.timeout(REQUEST_TIMEOUT_MS),
        ...(options.ended ? [options.ended] : []),
      ]),
    });
    if (path === '/logout' && response.status === 401)
      throw new PlayError('LOGOUT_REFUSED');
    envelope = await response.json();
  } catch (error) {
    if (error instanceof PlayError) throw error;
    throw new PlayError('UNREACHABLE');
  }
  if (
    !response.ok ||
    (path === '/logout' &&
      response.status !==
        ((envelope?.data as { ended?: boolean } | undefined)?.ended
          ? 200
          : 202)) ||
    envelope?.status !== 'SUCCESS' ||
    envelope.data === undefined ||
    envelope.data === null
  ) {
    throw new PlayError(envelope?.error?.code ?? 'UNREACHABLE');
  }
  return envelope.data;
}
