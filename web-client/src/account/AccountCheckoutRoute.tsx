import { validControlUiLoginCredentials } from '../api/accountControlUi';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
  type FormEvent,
  type Ref,
} from 'react';
import Alert from '@mui/material/Alert';
import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import CircularProgress from '@mui/material/CircularProgress';
import Stack from '@mui/material/Stack';
import TextField from '@mui/material/TextField';
import Typography from '@mui/material/Typography';
import { useQueryClient } from '@tanstack/react-query';
import {
  createAccountControlUiApi,
  type AccountControlUiApi,
} from '../api/accountControlUi';
import { createFirstInvoiceClient } from '../api/hostingFirstInvoice';
import HostingFirstInvoiceCheckout from '../billing/HostingFirstInvoiceCheckout';
import {
  loadHostingStripe,
  type HostingStripe,
} from '../billing/hostingStripe';
import { queryClient } from '../api/queryClient';
import {
  ControlUiSessionError,
  createControlUiSessionStore,
  type ControlUiCredentials,
  type ControlUiSessionStore,
} from './controlUiSession';

const subscriptionRoute =
  /^\/account\/subscriptions\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/checkout\/?$/i;
const publishableKeyPattern = /^pk_(test|live)_[A-Za-z0-9]+$/;
const retrySignInInstruction =
  'Account sign-in could not be confirmed. To retry now, re-enter the same secret and select Sign in.';
const freshEmailCodeHint =
  'If you use email codes, request a fresh code in a connected Telnet game client with a public world available: use WORLDS, then LOGIN <email>.';
const expiredSignInInstruction =
  'This browser can no longer retry the original sign-in. Start a new sign-in. ' +
  freshEmailCodeHint;

export interface AccountCheckoutRouteProps {
  pathname: string;
  sessionStore?: ControlUiSessionStore;
  api?: AccountControlUiApi;
  stripePublishableKey?: string;
  loadStripeClient?: (publishableKey: string) => Promise<HostingStripe>;
}

const defaultSessionStore = createControlUiSessionStore({
  origin: () => window.location.origin,
  fetchImpl: (input, init) => fetch(input, init),
  clearQueryCache: () => queryClient.clear(),
});
const defaultLoginApi = createAccountControlUiApi(
  () => window.location.origin,
  (input, init) => fetch(input, init)
);

function parseSubscriptionId(pathname: string): string | null {
  const match = subscriptionRoute.exec(pathname);
  const id = match?.[1].toLowerCase();
  return !id || id === '00000000-0000-0000-0000-000000000000' ? null : id;
}

export default function AccountCheckoutRoute({
  pathname,
  sessionStore = defaultSessionStore,
  api = defaultLoginApi,
  stripePublishableKey = import.meta.env.VITE_STRIPE_PUBLISHABLE_KEY,
  loadStripeClient = loadHostingStripe,
}: AccountCheckoutRouteProps) {
  const subscriptionId = parseSubscriptionId(pathname);
  const publishableKey = stripePublishableKey ?? '';
  useEffect(() => {
    if (!subscriptionId) return;
    const previous = document.title;
    document.title = 'Hosting checkout | FireMUD';
    return () => {
      document.title = previous;
    };
  }, [subscriptionId]);

  if (!subscriptionId) {
    return (
      <Box component="main" sx={{ maxWidth: 680, mx: 'auto', p: 3 }}>
        <Alert severity="error">This account checkout route is invalid.</Alert>
      </Box>
    );
  }

  if (api === defaultLoginApi && window.location.protocol !== 'https:') {
    return (
      <Box component="main" sx={{ maxWidth: 680, mx: 'auto', p: 3 }}>
        <Alert severity="error">
          Account checkout requires HTTPS. Open the secure checkout URL to sign
          in.
        </Alert>
      </Box>
    );
  }

  return (
    <ActiveAccountCheckoutRoute
      subscriptionId={subscriptionId}
      sessionStore={sessionStore}
      api={api}
      stripePublishableKey={publishableKey}
      loadStripeClient={loadStripeClient}
    />
  );
}

interface ActiveRouteProps {
  subscriptionId: string;
  sessionStore: ControlUiSessionStore;
  api: AccountControlUiApi;
  stripePublishableKey: string;
  loadStripeClient: (publishableKey: string) => Promise<HostingStripe>;
}

function ActiveAccountCheckoutRoute({
  subscriptionId,
  sessionStore,
  api,
  stripePublishableKey,
  loadStripeClient,
}: ActiveRouteProps) {
  const queryClient = useQueryClient();
  const session = useSyncExternalStore(
    sessionStore.subscribe,
    sessionStore.getSession,
    () => null
  );
  const previousIdentity = useRef<string | null>(session?.identity ?? null);
  const heading = useRef<HTMLHeadingElement>(null);
  const previousSubscription = useRef(subscriptionId);
  const outgoingCheckoutHadFocus = useRef(false);
  const recordOutgoingCheckoutFocus = useCallback((hadFocus: boolean) => {
    outgoingCheckoutHadFocus.current = hadFocus;
  }, []);
  const [signoutNotice, setSignoutNotice] = useState('');
  const sessionEndReason = useSyncExternalStore(
    sessionStore.subscribe,
    sessionStore.getSessionEndReason,
    () => null
  );

  useLayoutEffect(() => {
    const nextIdentity = session?.identity ?? null;
    if (previousIdentity.current !== nextIdentity) {
      const changedView =
        (previousIdentity.current === null) !== (nextIdentity === null);
      // A cache belongs to one memory-only authority identity. Clear it before
      // the next route's passive query effects can run.
      queryClient.clear();
      previousIdentity.current = nextIdentity;
      if (changedView) heading.current?.focus();
    }
  }, [queryClient, session?.identity]);

  useLayoutEffect(() => {
    if (previousSubscription.current === subscriptionId) return;
    previousSubscription.current = subscriptionId;
    if (
      outgoingCheckoutHadFocus.current &&
      document.activeElement === document.body
    ) {
      heading.current?.focus();
    }
    outgoingCheckoutHadFocus.current = false;
  }, [subscriptionId]);

  if (!session) {
    return (
      <AccountLoginForm
        api={api}
        sessionStore={sessionStore}
        notice={
          signoutNotice ||
          (sessionEndReason === 'rejected'
            ? 'Account no longer accepts this session. Sign in again to check Account status.'
            : sessionEndReason === 'expired'
              ? 'Your Account session expired. Sign in again to check Account status.'
              : '')
        }
        headingRef={heading}
        onSignedIn={() => setSignoutNotice('')}
      />
    );
  }

  return (
    <Box component="main" sx={{ maxWidth: 760, mx: 'auto', p: 3 }}>
      <Stack spacing={2}>
        <Stack
          direction="row"
          spacing={2}
          sx={{ alignItems: 'center', justifyContent: 'space-between' }}
        >
          <Box>
            <Typography variant="h4" component="h1" tabIndex={-1} ref={heading}>
              Hosting checkout
            </Typography>
            <Typography variant="body2" color="text.secondary">
              Signed in to Account {session.accountId}
            </Typography>
          </Box>
          <Button
            onClick={() => {
              sessionStore.signOut();
              setSignoutNotice(
                'Signed out on this browser. Account token revocation is not available here.'
              );
            }}
          >
            Sign out
          </Button>
        </Stack>
        <Typography variant="caption" color="text.secondary">
          Sign out clears this browser&apos;s in-memory session. It does not
          revoke the Account token or cancel a confirmation already sent.
        </Typography>
        <CheckoutForSession
          key={`${session.identity}:${subscriptionId}`}
          subscriptionId={subscriptionId}
          sessionStore={sessionStore}
          sessionIdentity={session.identity}
          onCheckoutUnmount={recordOutgoingCheckoutFocus}
          stripePublishableKey={stripePublishableKey}
          loadStripeClient={loadStripeClient}
        />
      </Stack>
    </Box>
  );
}

interface CheckoutProps {
  subscriptionId: string;
  sessionStore: ControlUiSessionStore;
  sessionIdentity: string;
  onCheckoutUnmount: (hadFocus: boolean) => void;
  stripePublishableKey: string;
  loadStripeClient: (publishableKey: string) => Promise<HostingStripe>;
}

type StripeLoadContext = Pick<CheckoutProps, 'sessionIdentity'> & {
  publishableKey: string;
  loader: CheckoutProps['loadStripeClient'];
};

type StripeLoadResult =
  | {
      context: StripeLoadContext;
      status: 'ready';
      stripe: HostingStripe;
    }
  | {
      context: StripeLoadContext;
      status: 'unavailable';
    };

function CheckoutForSession({
  subscriptionId,
  sessionStore,
  sessionIdentity,
  onCheckoutUnmount,
  stripePublishableKey,
  loadStripeClient,
}: CheckoutProps) {
  const checkoutRoot = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const scope = checkoutRoot.current;
    return () => {
      onCheckoutUnmount(scope?.contains(document.activeElement) ?? false);
    };
  }, [onCheckoutUnmount]);
  const [stripeLoadResult, setStripeLoadResult] =
    useState<StripeLoadResult | null>(null);
  const stripeContext = useMemo<StripeLoadContext>(
    () => ({
      sessionIdentity,
      publishableKey: stripePublishableKey,
      loader: loadStripeClient,
    }),
    [sessionIdentity, stripePublishableKey, loadStripeClient]
  );
  const client = useMemo(
    () =>
      createFirstInvoiceClient(
        sessionStore.getGatewayOrigin(),
        sessionStore.authenticatedRequest
      ),
    [sessionStore]
  );

  useEffect(() => {
    let current = true;
    if (!publishableKeyPattern.test(stripeContext.publishableKey)) return;
    void Promise.resolve()
      .then(() => stripeContext.loader(stripeContext.publishableKey))
      .then(
        (loaded) => {
          if (current) {
            setStripeLoadResult({
              context: stripeContext,
              status: 'ready',
              stripe: loaded,
            });
          }
        },
        () => {
          if (current) {
            setStripeLoadResult({
              context: stripeContext,
              status: 'unavailable',
            });
          }
        }
      );
    return () => {
      current = false;
    };
  }, [stripeContext]);

  const matchingResult =
    stripeLoadResult?.context === stripeContext ? stripeLoadResult : null;

  return (
    <Stack spacing={2} ref={checkoutRoot}>
      {!publishableKeyPattern.test(stripePublishableKey) ? (
        <Alert severity="error">
          Stripe authentication is unavailable because the publishable key is
          not configured. Account status recovery remains available.
        </Alert>
      ) : matchingResult?.status === 'unavailable' ? (
        <Alert severity="error">
          Stripe authentication is unavailable. Account status recovery remains
          available. Reload this page to retry loading Stripe.
        </Alert>
      ) : matchingResult?.status !== 'ready' ? (
        <Stack
          direction="row"
          spacing={1}
          sx={{ alignItems: 'center' }}
          role="status"
        >
          <CircularProgress size={20} />
          <Typography>Loading secure payment authentication.</Typography>
        </Stack>
      ) : null}
      <HostingFirstInvoiceCheckout
        subscriptionId={subscriptionId}
        client={client}
        stripeContext={stripeContext}
        isAccountSessionCurrent={() =>
          sessionStore.getSession()?.identity === sessionIdentity
        }
        stripe={
          matchingResult?.status === 'ready' ? matchingResult.stripe : null
        }
      />
    </Stack>
  );
}

interface LoginFormProps {
  api: AccountControlUiApi;
  sessionStore: ControlUiSessionStore;
  notice: string;
  headingRef: Ref<HTMLHeadingElement>;
  onSignedIn: () => void;
}

const recoveryEmailNotEntered = Symbol('recovery email not entered');

function AccountLoginForm({
  api,
  sessionStore,
  notice,
  headingRef,
  onSignedIn,
}: LoginFormProps) {
  const [email, setEmail] = useState('');
  const [secret, setSecret] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [invalidDraft, setInvalidDraft] = useState(false);
  const [sameRequestRecovery, setSameRequestRecovery] = useState(false);
  const signInFailure = useSyncExternalStore(
    sessionStore.subscribe,
    sessionStore.getSignInFailure,
    () => null
  );
  const canRetrySignIn = useSyncExternalStore(
    sessionStore.subscribe,
    () => sessionStore.canRetrySignIn(email.trim()),
    () => false
  );
  const hasLoginRecovery = useSyncExternalStore(
    sessionStore.subscribe,
    () => sessionStore.canRetrySignIn(),
    () => false
  );
  const hasExpiredLoginRecovery = useSyncExternalStore(
    sessionStore.subscribe,
    () => sessionStore.hasExpiredLoginRecovery(email.trim()),
    () => false
  );
  const loginPending = useSyncExternalStore(
    sessionStore.subscribe,
    sessionStore.isLoginPending,
    () => false
  );
  const recoveryPending = useSyncExternalStore(
    sessionStore.subscribe,
    sessionStore.isLoginRecoveryPending,
    () => false
  );
  const recoveryRefusalStatus = useSyncExternalStore(
    sessionStore.subscribe,
    () => sessionStore.getLoginRecoveryRefusal(email.trim() || undefined),
    () => null
  );
  const visibleMessage = loginPending
    ? recoveryPending
      ? 'Recovering the original sign-in. You can wait or start over.'
      : 'Signing in to Account. You can wait or start over.'
    : invalidDraft
      ? 'Check your email and primary authentication secret before signing in.'
      : recoveryRefusalStatus === 408
        ? 'The sign-in upload timed out. The earlier attempt is still unresolved. Re-enter the same secret or code before the recovery window expires.'
        : recoveryRefusalStatus === 429
          ? 'Account rate-limited this sign-in. Wait and re-enter the same secret or code before the recovery window expires.'
          : recoveryRefusalStatus === 409
            ? 'Account refused this retry. Check your secret, or select Start over. If you use email codes, you may need a fresh code.'
            : canRetrySignIn || (!email.trim() && hasLoginRecovery)
              ? retrySignInInstruction
              : sameRequestRecovery && hasLoginRecovery
                ? 'Enter the original email to recover that sign-in, or re-enter the secret for the selected email.'
                : sameRequestRecovery || hasExpiredLoginRecovery
                  ? expiredSignInInstruction
                  : signInFailure === 'denied'
                    ? 'Sign-in could not be completed. Check your email and primary authentication secret.'
                    : signInFailure === 'unavailable'
                      ? 'Account sign-in is temporarily unavailable. Try again later.'
                      : message;
  const locked = useRef(false);
  const emailInput = useRef<HTMLInputElement>(null);
  const focusEmailAfterReset = useRef(false);
  useLayoutEffect(() => {
    if (focusEmailAfterReset.current && !busy && !loginPending) {
      focusEmailAfterReset.current = false;
      emailInput.current?.focus();
    }
  }, [busy, hasLoginRecovery, loginPending]);
  const submissionGeneration = useRef(0);
  const recoverySecretRequestId = useRef<
    string | typeof recoveryEmailNotEntered | null
  >(null);
  const freshSecretAfterExpiry = useRef(false);
  const distinctDraftEmail = useRef<string | null>(null);
  const draftRecoveryState = useRef<'live' | 'expired' | null>(null);
  const clearExpiredRecoveryDraft = useCallback(() => {
    if (
      draftRecoveryState.current === 'expired' ||
      (draftRecoveryState.current === 'live' &&
        sessionStore.hasExpiredLoginRecovery())
    ) {
      draftRecoveryState.current = 'expired';
      setSecret('');
      return true;
    }
    return false;
  }, [sessionStore]);
  useEffect(
    () => sessionStore.subscribe(clearExpiredRecoveryDraft),
    [sessionStore, clearExpiredRecoveryDraft]
  );

  useLayoutEffect(() => {
    // Until the cleared value renders, an input or submit may still belong to
    // the old draft. Keep its provenance until that render completes.
    if (secret === '') {
      recoverySecretRequestId.current = null;
      draftRecoveryState.current = null;
      distinctDraftEmail.current = null;
      freshSecretAfterExpiry.current = false;
    }
  }, [secret]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (locked.current || busy || sessionStore.isLoginPending()) return;
    setInvalidDraft(false);
    if (clearExpiredRecoveryDraft()) return;
    if (!validControlUiLoginCredentials(email.trim(), secret)) {
      setInvalidDraft(true);
      return;
    }
    const recoveryRequestId = recoverySecretRequestId.current;
    if (
      recoveryRequestId === recoveryEmailNotEntered ||
      (recoveryRequestId !== null &&
        recoveryRequestId !==
          sessionStore.getLoginRecoveryRequestId(email.trim()))
    ) {
      setSecret('');
      setSameRequestRecovery(true);
      return;
    }
    recoverySecretRequestId.current = null;
    const generation = ++submissionGeneration.current;
    locked.current = true;
    setBusy(true);
    setMessage('');
    setSameRequestRecovery(false);
    const credentials: ControlUiCredentials = {
      email: email.trim(),
      secret,
    };
    setSecret('');
    try {
      sessionStore.discardLoginRecoveryIfEmailChanged(credentials.email);
      await sessionStore.signIn(api, credentials, recoveryRequestId);
      if (generation === submissionGeneration.current) onSignedIn();
    } catch (error) {
      if (generation !== submissionGeneration.current) return;
      if (
        error instanceof ControlUiSessionError &&
        error.code === 'SESSION_REPLACED'
      ) {
        setMessage('This sign-in attempt was replaced. Sign in again.');
      } else if (
        (error instanceof ControlUiSessionError &&
          error.code === 'LOGIN_RECOVERY_EXPIRED') ||
        sessionStore.canRetrySignIn(credentials.email)
      ) {
        setSameRequestRecovery(true);
      }
    } finally {
      credentials.secret = '';
      if (generation === submissionGeneration.current) {
        locked.current = false;
        setBusy(false);
      }
    }
  }

  return (
    <Box component="main" sx={{ maxWidth: 560, mx: 'auto', p: 3 }}>
      <Stack
        component="form"
        spacing={2}
        onSubmit={(event) => void submit(event)}
      >
        <Typography variant="h4" component="h1" tabIndex={-1} ref={headingRef}>
          Sign in to Account
        </Typography>
        <Typography>
          Sign in to review the existing hosting invoice. Sign-in does not
          authorize a payment.
        </Typography>
        {notice && <Alert severity="info">{notice}</Alert>}
        <TextField
          label="Account email"
          inputRef={emailInput}
          type="text"
          autoComplete="username"
          value={email}
          disabled={busy || loginPending}
          onChange={(event) => {
            setInvalidDraft(false);
            if (signInFailure !== null) sessionStore.clearSignInFailure();
            const nextEmail = event.target.value;
            const nextRecoveryId = sessionStore.getLoginRecoveryRequestId(
              nextEmail.trim()
            );
            const currentRecoveryId = recoverySecretRequestId.current;
            if (
              distinctDraftEmail.current !== null &&
              distinctDraftEmail.current !== nextEmail.trim().toLowerCase()
            ) {
              // A draft entered for a different account must not be rebound
              // to the original recovery (or submitted for a third account).
              draftRecoveryState.current = 'expired';
              setSecret('');
            } else if (!clearExpiredRecoveryDraft()) {
              if (
                secret &&
                nextRecoveryId !== null &&
                (currentRecoveryId === null ||
                  currentRecoveryId === recoveryEmailNotEntered)
              ) {
                recoverySecretRequestId.current = nextRecoveryId;
                freshSecretAfterExpiry.current = false;
              } else if (
                (currentRecoveryId !== null &&
                  currentRecoveryId !== recoveryEmailNotEntered &&
                  currentRecoveryId !== nextRecoveryId) ||
                (secret &&
                  !freshSecretAfterExpiry.current &&
                  sessionStore.hasExpiredLoginRecovery(nextEmail.trim()))
              ) {
                setSecret('');
              }
            }
            if (
              nextEmail.trim() !== email.trim() &&
              (sessionStore.canRetrySignIn(email.trim()) || sameRequestRecovery)
            ) {
              setMessage('');
              setSameRequestRecovery(false);
            }
            setEmail(nextEmail);
          }}
          slotProps={{ htmlInput: { maxLength: 254, inputMode: 'email' } }}
        />
        <TextField
          label="Primary authentication secret"
          helperText={visibleMessage ? undefined : freshEmailCodeHint}
          type="password"
          autoComplete="current-password"
          value={secret}
          disabled={busy || loginPending}
          onChange={(event) => {
            setInvalidDraft(false);
            if (signInFailure !== null) sessionStore.clearSignInFailure();
            const value = event.target.value;
            if (clearExpiredRecoveryDraft()) return;
            const key = email.trim().toLowerCase();
            // Classify only the email against the existing submission format;
            // the draft secret is intentionally irrelevant to identity binding.
            const completeEmail = validControlUiLoginCredentials(key, 'x');
            if (value !== '' && sessionStore.canRetrySignIn()) {
              if (
                !completeEmail ||
                recoverySecretRequestId.current === recoveryEmailNotEntered ||
                sessionStore.canRetrySignIn(email.trim())
              ) {
                draftRecoveryState.current = 'live';
              } else {
                distinctDraftEmail.current = key;
              }
            }
            if (value !== '' && sessionStore.hasExpiredLoginRecovery()) {
              const key = email.trim().toLowerCase();
              if (key) distinctDraftEmail.current = key;
            }
            // Only a draft started from an empty field after expiry can
            // survive selecting the expired email. Edits to an older draft
            // do not make it fresh.
            if (secret === '' && value !== '') {
              freshSecretAfterExpiry.current =
                sessionStore.hasExpiredLoginRecovery() &&
                !sessionStore.canRetrySignIn();
            }
            recoverySecretRequestId.current =
              value === ''
                ? null
                : (recoverySecretRequestId.current ??
                  sessionStore.getLoginRecoveryRequestId(email.trim()) ??
                  (!completeEmail && sessionStore.canRetrySignIn()
                    ? recoveryEmailNotEntered
                    : null));
            setSecret(value);
          }}
          slotProps={{ htmlInput: { maxLength: 1024 } }}
        />
        <Button
          type="submit"
          variant="contained"
          disabled={busy || loginPending || !email.trim() || !secret}
        >
          {busy || loginPending ? 'Signing in' : 'Sign in'}
        </Button>
        {(hasLoginRecovery || loginPending) && (
          <Button
            type="button"
            disabled={busy && !loginPending}
            onClick={() => {
              if ((locked.current || busy) && !loginPending) return;
              focusEmailAfterReset.current = true;
              submissionGeneration.current += 1;
              locked.current = false;
              setBusy(false);
              sessionStore.discardLoginRecovery();
              setSameRequestRecovery(false);
              setInvalidDraft(false);
              recoverySecretRequestId.current = null;
              setSecret('');
              setMessage('Start a new sign-in. ' + freshEmailCodeHint);
            }}
          >
            Start over
          </Button>
        )}
        {visibleMessage && (
          <Alert severity="error" role="status">
            {visibleMessage}
          </Alert>
        )}
        <Typography variant="caption" color="text.secondary">
          Sign out clears this browser&apos;s in-memory session. It does not
          confirm server-side token revocation.
        </Typography>
      </Stack>
    </Box>
  );
}
