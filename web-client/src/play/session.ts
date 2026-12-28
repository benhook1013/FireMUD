/** The Account calls that take a player from email and password to a one-use connect cookie. */

const AUTH = '/api/account/auth';
const REQUEST_TIMEOUT_MS = 20_000;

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
  readonly #ended = new AbortController();
  #pendingJoin: { realm: Realm; request: RealmRequest } | null = null;

  private constructor(token: string) {
    this.#token = token;
  }

  static async signIn(email: string, password: string): Promise<PlaySession> {
    const answer = await call<{ bootstrapToken: string }>('/player-bootstrap', {
      method: 'POST',
      body: { accountIdentifier: email, secret: password },
    });
    if (typeof answer.bootstrapToken !== 'string' || !answer.bootstrapToken) {
      throw new PlayError('UNREACHABLE');
    }
    return new PlaySession(answer.bootstrapToken);
  }

  /** Stops every open call and refuses new ones, so a late answer cannot replace the cookie. */
  end(): void {
    this.#pendingJoin = null;
    this.#ended.abort();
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
    envelope = await response.json();
  } catch {
    throw new PlayError('UNREACHABLE');
  }
  if (
    !response.ok ||
    envelope?.status !== 'SUCCESS' ||
    envelope.data === undefined ||
    envelope.data === null
  ) {
    throw new PlayError(envelope?.error?.code ?? 'UNREACHABLE');
  }
  return envelope.data;
}
