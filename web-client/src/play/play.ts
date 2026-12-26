import { PlayError, PlaySession, type Realm } from './session';
import { Terminal } from './terminal';

const MESSAGES: Record<string, string> = {
  AUTH_ACCOUNT_LOCKED: 'This account is locked.',
  AUTH_INVALID_CREDENTIALS: 'That email or password is not right.',
  AUTH_RETRY_LATER: 'Too many tries. Wait a while, then try again.',
  AUTH_UNAVAILABLE: 'The server is unavailable. Try again.',
  ADMISSION_POINTER_UNAVAILABLE: 'That world is not open right now.',
  CONNECT_REPLAY_PROTECTION_UNAVAILABLE:
    'Browser play is closed right now. Try again later.',
  CONNECT_SCOPE_MISMATCH: 'That world has just restarted. Try again.',
  PUBLIC_PRODUCTION_ADMISSION_DENIED: 'You cannot play in that world.',
  REALM_UNAVAILABLE: 'That world is not open right now.',
  TENANT_BILLING_BLOCKED: 'That world is not open right now.',
  UNREACHABLE: 'The server did not answer. Try again.',
};

/** Codes that mean the player must sign in again. */
const SIGN_IN_ENDED: Record<string, string> = {
  CONNECT_CONTEXT_INVALID: 'Your sign-in has ended. Sign in again.',
  AUTH_TOKEN_EXPIRED: 'Session expired. Sign in again.',
  AUTH_SESSION_REVOKED:
    'You were signed out because your account security changed.',
};

/** Runs the page in `play.html`. Nothing here is kept after the page closes. */
export function startPlayPage(): void {
  const status = byId('status');
  const signIn = byId<HTMLFormElement>('sign-in');
  const email = byId<HTMLInputElement>('email');
  const password = byId<HTMLInputElement>('password');
  const realms = byId('realms');
  const retryWorlds = byId<HTMLButtonElement>('retry-worlds');
  const join = byId('join');
  const game = byId('game');
  const reconnect = byId<HTMLButtonElement>('reconnect');
  const signOut = byId<HTMLButtonElement>('sign-out');

  let session: PlaySession | null = null;
  let realm: Realm | null = null;
  let socket: WebSocket | null = null;
  let running: object | null = null;
  let logout: (() => Promise<void>) | null = null;

  const terminal = new Terminal(
    byId('output'),
    byId<HTMLFormElement>('command-form'),
    byId<HTMLInputElement>('command'),
    (line) => {
      if (socket?.readyState !== WebSocket.OPEN) return false;
      socket.send(line);
      return true;
    }
  );

  function show(...visible: HTMLElement[]): void {
    for (const part of [signIn, realms, retryWorlds, join, game, reconnect]) {
      part.hidden = !visible.includes(part);
    }
    signOut.hidden = session === null && logout === null;
  }

  /** The same world again, or another one when there was a choice. */
  function offerAgain(): void {
    show(game, reconnect, ...(realms.childElementCount ? [realms] : []));
  }

  /** The page owns at most one connection. */
  function disconnect(): void {
    const old = socket;
    socket = null;
    old?.close();
  }

  function leave(message: string): void {
    session?.end();
    session = null;
    realm = null;
    running = null;
    disconnect();
    terminal.clear();
    realms.replaceChildren();
    status.textContent = message;
    show(signIn);
    email.focus();
  }

  async function logOut(): Promise<void> {
    if (signOut.disabled) return;
    if (session) {
      logout = session.beginLogout();
      session = null;
      running = null;
      realm = null;
      if (socket?.readyState === WebSocket.OPEN) socket.send('LOGOUT');
      disconnect();
      terminal.clear();
      realms.replaceChildren();
      show();
    }
    if (!logout) return;
    signOut.disabled = true;
    signOut.textContent = 'Log out';
    status.textContent = 'Logging out…';
    try {
      await logout();
      logout = null;
      leave('Logged out.');
    } catch {
      status.textContent = 'Could not confirm logout. Try again.';
      signOut.textContent = 'Retry logout';
    } finally {
      signOut.disabled = false;
    }
  }

  /** One step at a time; an answer that arrives after signing out is dropped. */
  async function step(
    message: string,
    action: () => Promise<void>,
    onFailure: () => void
  ): Promise<void> {
    if (running) return;
    const mine = {};
    running = mine;
    const signedIn = session !== null;
    status.textContent = message;
    try {
      await action();
    } catch (failure) {
      if (running !== mine) return;
      const code = failure instanceof PlayError ? failure.code : 'UNREACHABLE';
      if (signedIn && SIGN_IN_ENDED[code]) {
        leave(SIGN_IN_ENDED[code]);
      } else if (code === 'JOIN_REQUIRED') {
        status.textContent = 'You have not joined this world yet. Join it?';
        show(join);
      } else {
        status.textContent = MESSAGES[code] ?? `Refused: ${code}`;
        onFailure();
      }
    } finally {
      if (running === mine) running = null;
    }
  }

  function connect(joinFirst = false): Promise<void> {
    const chosen = realm;
    const current = session;
    if (running || !chosen || !current) return Promise.resolve();
    // Nothing offers a second connection until this one has opened or failed.
    show(...(game.hidden ? [] : [game]));
    return step(
      'Connecting…',
      async () => {
        if (joinFirst) await current.join(chosen);
        const requestId = await current.requestConnectCookie(chosen);
        if (session === current) open(chosen, requestId);
      },
      offerAgain
    );
  }

  function open(chosen: Realm, requestId: string): void {
    disconnect();
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws';
    // The request id shows Gateway that the cookie's token is this page's own.
    const next = new WebSocket(`${scheme}://${window.location.host}/ws/game`, [
      'firemud.play',
      requestId,
    ]);
    socket = next;
    let opened = false;
    next.addEventListener('open', () => {
      if (socket !== next) return;
      opened = true;
      // The connect cookie allows one LOGIN, and only for its first seconds.
      next.send('LOGIN');
      status.textContent = `Connected. Type PLAY ${chosen.tenantSlug}/${chosen.worldSlug}`;
      show(game);
      terminal.focus();
    });
    next.addEventListener('message', (event) => {
      if (socket === next && typeof event.data === 'string') {
        terminal.print(event.data);
      }
    });
    next.addEventListener('close', () => {
      if (socket !== next) return;
      socket = null;
      // A browser never says why a connection was refused.
      status.textContent = opened
        ? 'Disconnected.'
        : 'The game refused the connection.';
      offerAgain();
    });
  }

  function choose(choices: Realm[]): void {
    if (choices.length === 1) {
      realm = choices[0];
      return;
    }
    realms.replaceChildren(
      ...choices.map((choice) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.textContent = choice.label;
        button.addEventListener('click', () => {
          if (running) return;
          realm = choice;
          void connect();
        });
        return button;
      })
    );
    status.textContent = choices.length
      ? 'Choose a world.'
      : 'No world is open right now.';
    show(realms);
  }

  async function loadWorlds(): Promise<void> {
    const signedIn = session;
    if (!signedIn || running || realm) return;
    show();
    await step(
      'Loading worlds…',
      async () => {
        const choices = await signedIn.realms();
        if (session === signedIn) choose(choices);
      },
      () => show(retryWorlds)
    );
    if (session === signedIn && realm) await connect();
  }

  signIn.addEventListener('submit', (event) => {
    event.preventDefault();
    if (running || session || logout) return;
    const secret = password.value;
    password.value = '';
    void step(
      'Signing in…',
      async () => {
        session = await PlaySession.signIn(email.value.trim(), secret);
      },
      () => {
        show(signIn);
        password.focus();
      }
    ).then(loadWorlds);
  });
  retryWorlds.addEventListener('click', () => void loadWorlds());
  byId('join-yes').addEventListener('click', () => void connect(true));
  byId('join-no').addEventListener('click', () => {
    if (running) return;
    status.textContent = '';
    offerAgain();
  });
  reconnect.addEventListener('click', () => void connect());
  signOut.addEventListener('click', () => void logOut());

  show(signIn);
}

function byId<T extends HTMLElement = HTMLElement>(id: string): T {
  const element = document.getElementById(id);
  if (!element) throw new Error(`play.html has no #${id}`);
  return element as T;
}
