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
  answers = {
    '/player-bootstrap': { bootstrapToken: 'signed-in' },
    '/bootstrap/worlds': [WORLD],
    '/bootstrap/worlds/small/realms?tenantSlug=t': [REALM],
    '/connect-token': { requestId: 'r' },
    '/bootstrap/join': { success: true },
  };
  vi.stubGlobal('WebSocket', FakeSocket);
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    const path = url.replace('/api/account/auth', '');
    calls.push({ path, init });
    const answer = answers[path] as { refuse?: string };
    return answer.refuse
      ? Response.json(
          { status: 'ERROR', error: { code: answer.refuse, message: '' } },
          { status: 403 }
        )
      : Response.json({ status: 'SUCCESS', data: answer });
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

it('neither shows nor remembers a password typed after LOGIN', async () => {
  await play();
  type('LOOK');
  type('login player@example.test secret');
  expect(lines()).toEqual(['> LOOK', '> LOGIN']);
  const command = find<HTMLInputElement>('command');
  command.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp' }));
  expect(command.value).toBe('LOOK');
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
  expect(calls.some((call) => call.path === '/bootstrap/join')).toBe(false);

  answers['/connect-token'] = { requestId: 'r' };
  find('join-yes').click();
  await vi.waitFor(() => expect(FakeSocket.all).toHaveLength(1));
  expect(calls.filter((call) => call.path === '/bootstrap/join')).toHaveLength(
    1
  );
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

it('returns to the sign-in boxes when the sign-in has ended', async () => {
  const socket = await play();
  socket.close();
  answers['/bootstrap/worlds/small/realms?tenantSlug=t'] = {
    refuse: 'CONNECT_CONTEXT_INVALID',
  };
  find('reconnect').click();
  await vi.waitFor(() =>
    expect(status()).toBe('Your sign-in has ended. Sign in again.')
  );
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
  expect(status()).toBe('Signed out.');
});
