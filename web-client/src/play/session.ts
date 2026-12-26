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

/** Holds the sign-in in memory only, until `end`. */
export class PlaySession {
  readonly #token: string;
  readonly #ended = new AbortController();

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
  requestConnectCookie(realm: Realm): Promise<string> {
    return this.#onRealm('/connect-token', realm);
  }

  async join(realm: Realm): Promise<void> {
    await this.#onRealm('/bootstrap/join', realm);
  }

  /** Scopes are short-lived, so every action starts from a fresh one. */
  async #onRealm(path: string, realm: Realm): Promise<string> {
    const current = (await this.#realmRows(realm)).find(
      (row) => row.realmSlug === realm.realmSlug
    );
    if (!current) throw new PlayError('REALM_UNAVAILABLE');
    const requestId = crypto.randomUUID();
    await this.#call(path, {
      connectScopeId: current.connectScopeId,
      requestId,
    });
    return requestId;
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
