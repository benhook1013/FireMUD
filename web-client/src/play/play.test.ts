// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import page from '../../play.html?raw';
import { startPlayPage } from './play';

class FakeSocket extends EventTarget {
  static readonly OPEN = 1;
  static all: FakeSocket[] = [];
  readyState = 0;
  readonly sent: string[] = [];
  readonly url: string;
  readonly protocols: string[];

  constructor(url: string, protocols: string[]) {
    super();
    this.url = url;
    this.protocols = protocols;
    FakeSocket.all.push(this);
  }

  send(line: string) {
    this.sent.push(line);
  }

  close() {
    this.readyState = 3;
    this.dispatchEvent(new Event('close'));
  }

  accept() {
    this.readyState = 1;
    this.dispatchEvent(new Event('open'));
  }

  say(data: string) {
    this.dispatchEvent(new MessageEvent('message', { data }));
  }
}

type Answer = unknown | { refuse: string };

/** Stand-in for Account: the newest answer set for a path wins. */
let answers: Record<string, Answer>;
/** An answer waits for its path's promise, when there is one. */
let held: Record<string, Promise<void>>;
let calls: { path: string; init: RequestInit }[];

const WORLD = { tenantSlug: 't', worldSlug: 'small', displayName: 'Small' };
const REALM = {
  realmSlug: 'main',
  displayName: 'Main',
  connectScopeId: 'scope-1',
};

beforeEach(() => {
  document.body.innerHTML = new DOMParser().parseFromString(
    page,
    'text/html'
  ).body.innerHTML;
  FakeSocket.all = [];
  calls = [];
  held = {};
  answers = {
    '/player-bootstrap': {
      bootstrapToken: 'signed-in',
      issuedAt: new Date().toISOString(),
      expiresAt: new Date(Date.now() + 300_000).toISOString(),
    },
    '/bootstrap/worlds': [WORLD],
    '/bootstrap/worlds/small/realms?tenantSlug=t': [REALM],
    '/connect-token': { requestId: 'r' },
    '/bootstrap/join': { success: true },
    '/logout': { ended: true },
    '/ws/game/connect-token/revoke': {},
  };
  vi.stubGlobal('WebSocket', FakeSocket);
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    const path = url.replace('/api/account/auth', '');
    calls.push({ path, init });
    await held[path];
    init.signal?.throwIfAborted();
    const answer = answers[path] as {
      refuse?: string;
      ended?: boolean;
      status?: number;
      lostReply?: boolean;
      lost?: boolean;
    };
    if (answer.lostReply || answer.lost) throw new TypeError('Failed to fetch');
    if (path === '/ws/game/connect-token/revoke' && !answer.refuse)
      return new Response(null, { status: 204 });
    return answer.refuse
      ? Response.json(
          { status: 'ERROR', error: { code: answer.refuse, message: '' } },
          { status: answer.status ?? 403 }
        )
      : Response.json(
          { status: 'SUCCESS', data: answer },
          { status: answer.ended === false ? 202 : 200 }
        );
  });
  startPlayPage();
});

afterEach(() => vi.unstubAllGlobals());

const find = <T extends HTMLElement>(id: string) =>
  document.getElementById(id) as T;
const status = () => find('status').textContent;
const lines = () =>
  [...find('output').children].map((line) => line.textContent);
const submit = (id: string) =>
  find(id).dispatchEvent(new Event('submit', { cancelable: true }));

function signIn() {
  find<HTMLInputElement>('email').value = 'player@example.test';
  find<HTMLInputElement>('password').value = 'a password';
  submit('sign-in');
}

function type(line: string) {
  find<HTMLInputElement>('command').value = line;
  submit('command-form');
}

async function play() {
  signIn();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  const socket = FakeSocket.all[0];
  socket.accept();
  return socket;
}

it('signs in, connects, logs in at once and shows replies as plain text', async () => {
  const socket = await play();

  expect(find<HTMLInputElement>('password').value).toBe('');
  expect(socket.url).toBe('ws://localhost:3000/ws/game');
  expect(socket.sent).toEqual(['LOGIN']);
  expect(status()).toBe('Connected. Type PLAY t/small');
  const connect = calls.at(-1)!;
  expect(connect.path).toBe('/connect-token');
  expect(new Headers(connect.init.headers).get('Authorization')).toBe(
    'Bearer signed-in'
  );
  expect(JSON.parse(connect.init.body as string).connectScopeId).toBe(
    'scope-1'
  );
  // Gateway checks that this page, not another tab, asked for the cookie's token.
  expect(socket.protocols).toEqual([
    'firemud.play',
    JSON.parse(connect.init.body as string).requestId,
  ]);
  expect(localStorage).toHaveLength(0);
  expect(sessionStorage).toHaveLength(0);

  type('LOOK');
  socket.say('<img src=x onerror=alert(1)>\nA quiet school.');
  expect(socket.sent.at(-1)).toBe('LOOK');
  expect(lines()).toEqual([
    '> LOOK',
    '<img src=x onerror=alert(1)>\nA quiet school.',
  ]);
  expect(document.querySelector('#output img')).toBeNull();
});

it('neither shows nor remembers a password typed after LOGIN or LOGON', async () => {
  await play();
  const command = find<HTMLInputElement>('command');
  const up = () =>
    command.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp' }));
  type('LOOK');
  type('WHO');
  up();
  up();
  expect(command.value).toBe('LOOK');
  type('login player@example.test secret');
  type('logon player@example.test secret');
  expect(lines()).toEqual(['> LOOK', '> WHO', '> LOGIN', '> LOGON']);
  up();
  expect(command.value).toBe('WHO');
});

it('stays on the sign-in boxes after a wrong password', async () => {
  answers['/player-bootstrap'] = { refuse: 'AUTH_INVALID_CREDENTIALS' };
  signIn();
  await vi.waitFor(() =>
    expect(status()).toBe('That email or password is not right.')
  );
  expect(find('sign-in').hidden).toBe(false);
  expect(FakeSocket.all).toHaveLength(0);
});

it('asks before joining and joins only on yes', async () => {
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  expect(status()).toBe('You have not joined this world yet. Join it?');
  expect(calls.some((call) => call.path === '/bootstrap/join')).toBe(false);

  answers['/connect-token'] = { requestId: 'r' };
  find('join-yes').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(calls.filter((call) => call.path === '/bootstrap/join')).toHaveLength(
    1
  );
  expect(find('join').hidden).toBe(true);
});

it('connects only after JOIN has succeeded', async () => {
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  answers['/connect-token'] = { requestId: 'r' };
  const joinCalls = () =>
    calls.filter((call) => call.path === '/bootstrap/join');
  answers['/bootstrap/join'] = { refuse: 'PUBLIC_PRODUCTION_ADMISSION_DENIED' };
  const release = hold('/bootstrap/join');
  find('join-yes').click();
  await vi.waitFor(() => expect(joinCalls()).toHaveLength(1));
  expect(connectCalls()).toHaveLength(1);

  release();
  await vi.waitFor(() =>
    expect(status()).toBe('You cannot play in that world.')
  );
  expect(connectCalls()).toHaveLength(1);
  expect(FakeSocket.all).toHaveLength(0);
});

it('retries world discovery after a 503 without sending credentials again', async () => {
  answers['/bootstrap/worlds'] = { refuse: 'AUTH_UNAVAILABLE', status: 503 };
  signIn();
  const retry = find('retry-worlds');
  await vi.waitFor(() => expect(retry.hidden).toBe(false));
  expect(find('sign-in').hidden).toBe(true);
  expect(find('sign-out').hidden).toBe(false);
  expect(find<HTMLInputElement>('password').value).toBe('');

  answers['/bootstrap/worlds'] = [WORLD];
  retry.click();
  retry.click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(retry.hidden).toBe(true);
  expect(calls.filter((c) => c.path === '/player-bootstrap')).toHaveLength(1);
  const worlds = calls.filter((c) => c.path === '/bootstrap/worlds');
  expect(worlds).toHaveLength(2);
  for (const { init } of worlds) {
    expect(new Headers(init.headers).get('Authorization')).toBe(
      'Bearer signed-in'
    );
    expect(init.body).toBeUndefined();
  }
});

it('returns to sign-in when world discovery reports an expired session', async () => {
  answers['/bootstrap/worlds'] = {
    refuse: 'CONNECT_CONTEXT_INVALID',
    status: 401,
  };
  signIn();
  await vi.waitFor(() =>
    expect(status()).toBe('Your sign-in has ended. Sign in again.')
  );
  expect(find('sign-in').hidden).toBe(false);
  expect(find('retry-worlds').hidden).toBe(true);
  expect(find('sign-out').hidden).toBe(true);
});

it('drops a late world retry when the player logs out', async () => {
  answers['/bootstrap/worlds'] = { refuse: 'AUTH_UNAVAILABLE', status: 503 };
  signIn();
  await vi.waitFor(() => expect(find('retry-worlds').hidden).toBe(false));
  const release = hold('/bootstrap/worlds');
  answers['/bootstrap/worlds'] = [WORLD];
  find('retry-worlds').click();
  const retry = calls.at(-1)!;
  expect(retry.path).toBe('/bootstrap/worlds');
  find('sign-out').click();
  expect(retry.init.signal!.aborted).toBe(true);
  release();
  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
  expect(find('retry-worlds').hidden).toBe(true);
  expect(connectCalls()).toHaveLength(0);
});

it.each([
  { refuse: 'AUTH_UNAVAILABLE' },
  { refuse: 'ENTITLEMENT_UNAVAILABLE' },
  { refuse: 'ADMISSION_POINTER_UNAVAILABLE' },
  { lost: true },
])(
  'retries the original unresolved JOIN before requesting a fresh cookie (%j)',
  async (failure) => {
    answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
    signIn();
    await vi.waitFor(() => expect(find('join').hidden).toBe(false));

    answers['/bootstrap/join'] = failure;
    find('join-yes').click();
    await vi.waitFor(() => expect(find('reconnect').hidden).toBe(false));
    const joinRequests = () =>
      calls
        .filter((call) => call.path === '/bootstrap/join')
        .map((call) => JSON.parse(call.init.body as string));
    const original = joinRequests()[0];
    expect(original.connectScopeId).toBe('scope-1');
    expect(connectCalls()).toHaveLength(1);
    expect(FakeSocket.all).toHaveLength(0);

    answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = [
      { ...REALM, connectScopeId: 'fresh-cookie-scope' },
    ];
    answers['/bootstrap/join'] = { success: true };
    answers['/connect-token'] = { requestId: 'r' };
    find('reconnect').click();
    await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
    expect(joinRequests()).toEqual([original, original]);
    const cookie = JSON.parse(connectCalls().at(-1)!.init.body as string);
    expect(cookie.connectScopeId).toBe('fresh-cookie-scope');
    expect(cookie.requestId).not.toBe(original.requestId);
    expect(FakeSocket.all[0].protocols[1]).toBe(cookie.requestId);
    expect(localStorage).toHaveLength(0);
    expect(sessionStorage).toHaveLength(0);

    FakeSocket.all[0].close();
    find('reconnect').click();
    await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(2));
    expect(joinRequests()).toHaveLength(2);
  }
);

it.each(['CONNECT_SCOPE_INVALID', 'PUBLIC_PRODUCTION_ADMISSION_DENIED'])(
  'requires new confirmation and a new JOIN after definitive %s',
  async (code) => {
    answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
    signIn();
    await vi.waitFor(() => expect(find('join').hidden).toBe(false));
    answers['/bootstrap/join'] = { refuse: code };
    find('join-yes').click();
    await vi.waitFor(() => expect(find('reconnect').hidden).toBe(false));
    const joinRequests = () =>
      calls
        .filter((call) => call.path === '/bootstrap/join')
        .map((call) => JSON.parse(call.init.body as string));
    const original = joinRequests()[0];
    answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = [
      { ...REALM, connectScopeId: 'scope-2' },
    ];
    find('reconnect').click();
    await vi.waitFor(() => expect(find('join').hidden).toBe(false));
    expect(joinRequests()).toHaveLength(1);
    answers['/bootstrap/join'] = { success: true };
    answers['/connect-token'] = { requestId: 'r' };
    find('join-yes').click();
    await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
    expect(joinRequests()[1].connectScopeId).toBe('scope-2');
    expect(joinRequests()[1].requestId).not.toBe(original.requestId);
  }
);

it('stops retrying an uncertain JOIN when Account reports its scope has expired', async () => {
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  answers['/bootstrap/join'] = { refuse: 'AUTH_UNAVAILABLE' };
  find('join-yes').click();
  await vi.waitFor(() => expect(find('reconnect').hidden).toBe(false));
  const joinRequests = () =>
    calls
      .filter((call) => call.path === '/bootstrap/join')
      .map((call) => JSON.parse(call.init.body as string));
  const original = joinRequests()[0];

  answers['/bootstrap/join'] = { refuse: 'CONNECT_SCOPE_INVALID' };
  find('reconnect').click();
  await vi.waitFor(() =>
    expect(status()).toBe('Refused: CONNECT_SCOPE_INVALID')
  );
  expect(joinRequests()).toEqual([original, original]);
  expect(connectCalls()).toHaveLength(1);

  answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = [
    { ...REALM, connectScopeId: 'scope-after-expiry' },
  ];
  find('reconnect').click();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  expect(joinRequests()).toHaveLength(2);
  answers['/bootstrap/join'] = { success: true };
  answers['/connect-token'] = { requestId: 'r' };
  find('join-yes').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(joinRequests()[2].connectScopeId).toBe('scope-after-expiry');
  expect(joinRequests()[2].requestId).not.toBe(original.requestId);
});

it('discards a pending JOIN when the caller signs out', async () => {
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  answers['/bootstrap/join'] = { lost: true };
  find('join-yes').click();
  await vi.waitFor(() => expect(find('reconnect').hidden).toBe(false));
  const joins = () => calls.filter((call) => call.path === '/bootstrap/join');
  const original = JSON.parse(joins()[0].init.body as string);
  find('sign-out').click();

  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
  answers['/player-bootstrap'] = {
    bootstrapToken: 'new-caller',
    issuedAt: new Date().toISOString(),
    expiresAt: new Date(Date.now() + 300_000).toISOString(),
  };
  answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = [
    { ...REALM, connectScopeId: 'new-caller-scope' },
  ];
  signIn();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  expect(joins()).toHaveLength(1);
  answers['/bootstrap/join'] = { success: true };
  answers['/connect-token'] = { requestId: 'r' };
  find('join-yes').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  const next = JSON.parse(joins()[1].init.body as string);
  expect(next.connectScopeId).toBe('new-caller-scope');
  expect(next.requestId).not.toBe(original.requestId);
  expect(new Headers(joins()[1].init.headers).get('Authorization')).toBe(
    'Bearer new-caller'
  );
});

it('does not replay a pending JOIN after explicitly changing the world', async () => {
  answers['/bootstrap/worlds'] = [
    WORLD,
    { tenantSlug: 't', worldSlug: 'big', displayName: 'Big' },
  ];
  answers['/bootstrap/worlds/big/realms?tenantSlug=t'] = [
    { ...REALM, connectScopeId: 'big-scope' },
  ];
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(status()).toBe('Choose a world.'));
  const choices = [...find('realms').querySelectorAll('button')];
  choices[0].click();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  answers['/bootstrap/join'] = { refuse: 'AUTH_UNAVAILABLE' };
  find('join-yes').click();
  await vi.waitFor(() => expect(find('reconnect').hidden).toBe(false));
  const joinRequests = () =>
    calls
      .filter((call) => call.path === '/bootstrap/join')
      .map((call) => JSON.parse(call.init.body as string));
  const original = joinRequests()[0];
  choices[1].click();
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  expect(joinRequests()).toHaveLength(1);
  answers['/bootstrap/join'] = { success: true };
  answers['/connect-token'] = { requestId: 'r' };
  find('join-yes').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(joinRequests()[1].connectScopeId).toBe('big-scope');
  expect(joinRequests()[1].requestId).not.toBe(original.requestId);
});

it('offers several worlds and leaves out one that is closed', async () => {
  answers['/bootstrap/worlds'] = [
    WORLD,
    { tenantSlug: 't', worldSlug: 'big', displayName: 'Big' },
    { tenantSlug: 't', worldSlug: 'shut', displayName: 'Shut' },
  ];
  answers['/bootstrap/worlds/big/realms?tenantSlug=t'] = [REALM];
  answers['/bootstrap/worlds/shut/realms?tenantSlug=t'] = {
    refuse: 'ADMISSION_POINTER_UNAVAILABLE',
  };
  signIn();
  await vi.waitFor(() => expect(status()).toBe('Choose a world.'));
  const choices = [...find('realms').querySelectorAll('button')];
  expect(choices.map((choice) => choice.textContent)).toEqual([
    'Small: Main',
    'Big: Main',
  ]);
  choices[1].click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  FakeSocket.all[0].accept();
  expect(status()).toBe('Connected. Type PLAY t/big');
});

it('reconnects only when asked, with a new token, and keeps the text', async () => {
  const socket = await play();
  socket.say('A quiet school.');
  socket.close();
  expect(status()).toBe('Disconnected.');
  expect(FakeSocket.all).toHaveLength(1);

  find('reconnect').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(2));
  const requests = calls
    .filter((call) => call.path === '/connect-token')
    .map((call) => JSON.parse(call.init.body as string).requestId);
  expect(new Set(requests).size).toBe(2);
  FakeSocket.all[1].close();
  expect(status()).toBe('The game refused the connection.');
  expect(lines()).toEqual(['A quiet school.']);
});

it.each([
  ['CONNECT_CONTEXT_INVALID', 'Your sign-in has ended. Sign in again.'],
  ['AUTH_TOKEN_EXPIRED', 'Session expired. Sign in again.'],
  [
    'AUTH_SESSION_REVOKED',
    'You were signed out because your account security changed.',
  ],
])('returns to the sign-in boxes after %s', async (code, message) => {
  const socket = await play();
  socket.close();
  answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = {
    refuse: code,
  };
  find('reconnect').click();
  await vi.waitFor(() => expect(status()).toBe(message));
  expect(find('sign-in').hidden).toBe(false);
  expect(find('game').hidden).toBe(true);
});

it('signing out while connecting opens nothing and clears the text', async () => {
  const socket = await play();
  socket.say('A quiet school.');
  socket.close();
  find('reconnect').click();
  find('sign-out').click();
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(FakeSocket.all).toHaveLength(1);
  expect(lines()).toEqual([]);
  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
});

/** Holds a path's next answers back until the returned function is called. */
function hold(path: string): () => void {
  let release = () => {};
  held[path] = new Promise((resolve) => (release = resolve));
  return () => {
    delete held[path];
    release();
  };
}

const connectCalls = () =>
  calls.filter((call) => call.path === '/connect-token');

it('keeps one connection however often reconnect is pressed', async () => {
  (await play()).close();
  const reconnect = find<HTMLButtonElement>('reconnect');
  reconnect.click();
  reconnect.click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(2));
  // The next connection has not opened yet, and nothing offers another one.
  expect(reconnect.hidden).toBe(true);
  expect(connectCalls()).toHaveLength(2);

  // Even a press that gets through replaces the old connection.
  reconnect.click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(3));
  expect(FakeSocket.all[1].readyState).toBe(3);
  FakeSocket.all[2].accept();
  find('sign-out').click();
  expect(FakeSocket.all.map((socket) => socket.readyState)).toEqual([3, 3, 3]);
  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
});

it('ignores a second world while the first is connecting', async () => {
  answers['/bootstrap/worlds'] = [
    WORLD,
    { tenantSlug: 't', worldSlug: 'big', displayName: 'Big' },
  ];
  answers['/bootstrap/worlds/big/realms?tenantSlug=t'] = [REALM];
  signIn();
  await vi.waitFor(() => expect(status()).toBe('Choose a world.'));
  const release = hold('/connect-token');
  const [small, big] = find('realms').querySelectorAll('button');
  small.click();
  big.click();
  release();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  FakeSocket.all[0].accept();
  expect(status()).toBe('Connected. Type PLAY t/small');
});

it('stops the old connect call on sign-out, so it cannot reach the next sign-in', async () => {
  const release = hold('/connect-token');
  signIn();
  await vi.waitFor(() => expect(connectCalls()).toHaveLength(1));
  find('sign-out').click();
  expect(connectCalls()[0].init.signal!.aborted).toBe(true);
  release();

  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
  answers['/player-bootstrap'] = {
    bootstrapToken: 'second',
    issuedAt: new Date().toISOString(),
    expiresAt: new Date(Date.now() + 300_000).toISOString(),
  };
  signIn();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(connectCalls()).toHaveLength(2);
  const [, second] = connectCalls();
  expect(second.init.signal!.aborted).toBe(false);
  expect(new Headers(second.init.headers).get('Authorization')).toBe(
    'Bearer second'
  );
});

it('asks for no cookie when signed out before the world was read', async () => {
  const release = hold('/bootstrap/worlds/small/realms?tenantSlug=t');
  signIn();
  await vi.waitFor(() => expect(calls).toHaveLength(3));
  release();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  FakeSocket.all[0].close();

  const releaseAgain = hold('/bootstrap/worlds/small/realms?tenantSlug=t');
  const before = connectCalls().length;
  find('reconnect').click();
  find('sign-out').click();
  releaseAgain();
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(connectCalls()).toHaveLength(before);
});

it('lets the player pick another world after one could not be entered', async () => {
  answers['/bootstrap/worlds'] = [
    WORLD,
    { tenantSlug: 't', worldSlug: 'big', displayName: 'Big' },
  ];
  answers['/bootstrap/worlds/big/realms?tenantSlug=t'] = [REALM];
  answers['/connect-token'] = { refuse: 'JOIN_REQUIRED' };
  signIn();
  await vi.waitFor(() => expect(status()).toBe('Choose a world.'));
  const [small, big] = find('realms').querySelectorAll('button');
  small.click();
  expect(find('realms').hidden).toBe(true);
  await vi.waitFor(() => expect(find('join').hidden).toBe(false));
  find('join-no').click();
  expect(find('join').hidden).toBe(true);
  expect(find('reconnect').hidden).toBe(false);
  expect(find('realms').hidden).toBe(false);
  expect(calls.some((call) => call.path === '/bootstrap/join')).toBe(false);

  answers['/connect-token'] = { requestId: 'r' };
  small.click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  FakeSocket.all[0].close();
  expect(find('realms').hidden).toBe(false);

  big.click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(2));
  FakeSocket.all[1].accept();
  expect(status()).toBe('Connected. Type PLAY t/big');
  expect(find('realms').hidden).toBe(true);
});

it('stops play immediately and clears only the cookie requested by this page', async () => {
  const socket = await play();
  const release = hold('/logout');
  find('sign-out').click();
  find('sign-out').click();
  expect(status()).toBe('Logging out…');
  expect(socket.sent.at(-1)).toBe('LOGOUT');
  expect(socket.readyState).toBe(3);
  expect(find('sign-in').hidden).toBe(true);
  expect(find('reconnect').hidden).toBe(true);
  const end = calls.at(-1)!;
  expect(end.path).toBe('/logout');
  expect(end.init.method).toBe('POST');
  expect(new Headers(end.init.headers).get('Authorization')).toBe(
    'Bearer signed-in'
  );
  expect(calls.filter((c) => c.path === '/logout')).toHaveLength(1);
  release();
  await vi.waitFor(() => expect(status()).toBe('Logged out.'));
  const revoke = calls.at(-1)!;
  expect(revoke.path).toBe('/ws/game/connect-token/revoke');
  expect(revoke.init.method).toBe('POST');
  expect(new Headers(revoke.init.headers).get('X-CSRF-Token')).toBe(
    socket.protocols[1]
  );
  expect(new Headers(revoke.init.headers).has('Authorization')).toBe(false);
  expect(revoke.init.body).toBeUndefined();
  expect(localStorage).toHaveLength(0);
  expect(sessionStorage).toHaveLength(0);
});

it('waits for Account confirmation and uses the same request while pending', async () => {
  await play();
  answers['/logout'] = { ended: false };
  vi.useFakeTimers();
  try {
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(100);
    expect(status()).toBe('Logging out…');
    expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
    answers['/logout'] = { ended: true };
    await vi.advanceTimersByTimeAsync(2000);
    expect(status()).toBe('Logged out.');
    const ids = calls
      .filter((c) => c.path === '/logout')
      .map((c) => new Headers(c.init.headers).get('Idempotency-Key'));
    expect(ids).toHaveLength(2);
    expect(ids[0]).toBeTruthy();
    expect(ids[1]).toBe(ids[0]);
  } finally {
    vi.useRealTimers();
  }
});

it.each(['/logout', '/ws/game/connect-token/revoke'])(
  'keeps play stopped when %s is unconfirmed',
  async (path) => {
    await play();
    answers[path] = { refuse: 'AUTH_UNAVAILABLE' };
    find('sign-out').click();
    await vi.waitFor(() =>
      expect(status()).toBe('Could not confirm logout. Try again.')
    );
    expect(find('sign-in').hidden).toBe(true);
    expect(find('reconnect').hidden).toBe(true);
    expect(find('sign-out').textContent).toBe('Retry logout');
    answers[path] = { ended: true };
    find('sign-out').click();
    await vi.waitFor(() => expect(status()).toBe('Logged out.'));
    const ids = calls
      .filter((c) => c.path === '/logout')
      .map((c) => new Headers(c.init.headers).get('Idempotency-Key'));
    expect(new Set(ids).size).toBe(1);
    expect(ids).toHaveLength(path === '/logout' ? 2 : 1);
  }
);

it('clears only the cookie after playing long past sign-in expiry', async () => {
  vi.useFakeTimers();
  try {
    const socket = await play();
    await vi.advanceTimersByTimeAsync(600_000);
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(1);
    expect(socket.readyState).toBe(3);
    expect(calls.some((c) => c.path === '/logout')).toBe(false);
    expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
    expect(status()).toBe('Logged out.');
  } finally {
    vi.useRealTimers();
  }
});

it('waits for a late cookie after a recent expiry, including the clock skew', async () => {
  vi.useFakeTimers();
  try {
    await play();
    await vi.advanceTimersByTimeAsync(305_000);
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(28_000);
    expect(calls.some((c) => c.path === '/logout')).toBe(false);
    expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
    expect(status()).toBe('Logging out…');
    await vi.advanceTimersByTimeAsync(2100);
    expect(status()).toBe('Logged out.');
  } finally {
    vi.useRealTimers();
  }
});

it('does not skip the Account logout when the wall clock jumps', async () => {
  vi.useFakeTimers();
  try {
    await play();
    vi.setSystemTime(Date.now() + 600_000);
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(1);
    expect(calls.filter((c) => c.path === '/logout')).toHaveLength(1);
    expect(status()).toBe('Logged out.');
  } finally {
    vi.useRealTimers();
  }
});

it('recovers a never-recorded logout through the owner-proven expired outcome', async () => {
  vi.useFakeTimers();
  try {
    await play();
    answers['/logout'] = { lostReply: true };
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(600_000);
    expect(status()).toBe('Could not confirm logout. Try again.');
    answers['/logout'] = { ended: true, expiredWithoutIntent: true };
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(1);
    expect(status()).toBe('Logged out.');
    expect(find('sign-in').hidden).toBe(false);
    const attempts = calls.filter((c) => c.path === '/logout');
    expect(attempts).toHaveLength(2);
    const headers = attempts.map((c) => new Headers(c.init.headers));
    expect(headers[0].get('Idempotency-Key')).toBe(
      headers[1].get('Idempotency-Key')
    );
    expect(headers[1].get('Authorization')).toBe('Bearer signed-in');
  } finally {
    vi.useRealTimers();
  }
});

it.each([
  ['503', { refuse: 'AUTH_UNAVAILABLE', status: 503 }],
  ['lost reply', { lostReply: true }],
])(
  'retries the exact logout after a %s, expiry and a 401',
  async (_, failure) => {
    await play();
    answers['/logout'] = failure;
    vi.useFakeTimers();
    try {
      find('sign-out').click();
      await vi.advanceTimersByTimeAsync(600_000);
      expect(status()).toBe('Could not confirm logout. Try again.');

      answers['/logout'] = { refuse: 'CONNECT_CONTEXT_INVALID', status: 401 };
      find('sign-out').click();
      await vi.advanceTimersByTimeAsync(1);
      expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
      expect(status()).toBe('Could not confirm logout. Try again.');
      expect(find('sign-out').textContent).toBe('Retry logout');

      answers['/logout'] = { ended: true };
      find('sign-out').click();
      await vi.advanceTimersByTimeAsync(1);
      expect(status()).toBe('Logged out.');
      const attempts = calls.filter((c) => c.path === '/logout');
      expect(attempts).toHaveLength(3);
      const id = new Headers(attempts[0].init.headers).get('Idempotency-Key');
      expect(id).toBeTruthy();
      for (const { init } of attempts) {
        const headers = new Headers(init.headers);
        expect(headers.get('Idempotency-Key')).toBe(id);
        expect(headers.get('Authorization')).toBe('Bearer signed-in');
      }
    } finally {
      vi.useRealTimers();
    }
  }
);

it('counts sign-in from send but waits out a cookie even with a delayed reply', async () => {
  vi.useFakeTimers();
  try {
    const release = hold('/player-bootstrap');
    signIn();
    await vi.advanceTimersByTimeAsync(1500);
    release();
    await vi.advanceTimersByTimeAsync(1);
    FakeSocket.all[0].accept();
    await vi.advanceTimersByTimeAsync(299_000);
    find('sign-out').click();
    await vi.advanceTimersByTimeAsync(35_000);
    expect(calls.some((c) => c.path === '/logout')).toBe(false);
    expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
    expect(status()).toBe('Logging out…');
    await vi.advanceTimersByTimeAsync(1000);
    expect(status()).toBe('Logged out.');
  } finally {
    vi.useRealTimers();
  }
});

it.each([0, 295_000])(
  'keeps a first logout at %d ms unconfirmed after a 401',
  async (elapsed) => {
    await play();
    const release = hold('/logout');
    answers['/logout'] = { refuse: 'CONNECT_CONTEXT_INVALID', status: 401 };
    vi.useFakeTimers();
    try {
      await vi.advanceTimersByTimeAsync(elapsed);
      find('sign-out').click();
      expect(calls.at(-1)!.path).toBe('/logout');
      await vi.advanceTimersByTimeAsync(6000);
      release();
      await vi.advanceTimersByTimeAsync(600_000);
      expect(calls.at(-1)!.path).toBe('/ws/game/connect-token/revoke');
      expect(status()).toBe('Could not confirm logout. Try again.');
      expect(find('sign-in').hidden).toBe(true);
      expect(find('sign-out').textContent).toBe('Retry logout');
      expect(calls.filter((c) => c.path === '/logout')).toHaveLength(1);
    } finally {
      vi.useRealTimers();
    }
  }
);
