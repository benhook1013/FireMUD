import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import Alert from '@mui/material/Alert';
import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Checkbox from '@mui/material/Checkbox';
import FormControlLabel from '@mui/material/FormControlLabel';
import Stack from '@mui/material/Stack';
import TextField from '@mui/material/TextField';
import Typography from '@mui/material/Typography';
import {
  FirstInvoiceError,
  formatFirstInvoiceAmount,
  sameCharge,
  type FirstInvoice,
  type FirstInvoiceClient,
} from '../api/hostingFirstInvoice';
import type { HostingStripe } from './hostingStripe';

interface Props {
  subscriptionId: string;
  client: FirstInvoiceClient;
  stripeContext: object;
  stripe: HostingStripe | null;
  isAccountSessionCurrent: () => boolean;
}

interface Attempt {
  invoice: FirstInvoice;
  attemptDeadline: number;
  requestId: string;
  reauthenticationRequestId: string;
  evidenceId?: string;
  dispatched: boolean;
  authorizationRequestId?: string;
}

function attemptDeadline(invoice: FirstInvoice): number {
  return (
    performance.now() + Math.max(0, Date.parse(invoice.expiresAt) - Date.now())
  );
}

const unretainedOpeningProofNotice =
  'Account did not retain this opening authentication. Review the same charge and explicitly retry.';
const refusedOpeningProofNotice =
  'Account refused this exact authentication retry. Check Account status and explicitly renew the same operation if it is still available.';

function canRetryUnretainedOpeningProof(
  invoice: FirstInvoice | undefined,
  original: Attempt
): boolean {
  return (
    invoice?.state === 'AWAITING_PAYMENT' &&
    invoice.authorizationVersion === 0 &&
    invoice.confirmationRequestId === null &&
    invoice.preRowOriginalRequestId === null &&
    sameCharge(invoice, original.invoice) &&
    Date.now() < Date.parse(invoice.expiresAt)
  );
}

const credentialRefusalNotice =
  'Account refused the primary authentication secret. Check the email and secret, then review and authorize this exact charge again.';

const paymentRateLimitNotice =
  'Too many payment requests. Wait before retrying the same operation. This request did not reach Account.';
const paymentRateLimitWithUncertaintyNotice =
  'Too many payment requests. Wait before retrying the same operation. The earlier confirmation is still unresolved.';

/**
 * Mount under QueryClientProvider only from the App-owned account checkout
 * route, after its memory-only control-ui session is active. The route keys
 * this component by session identity and subscription so either change unmounts
 * it; mounting, remounting, or browser navigation never authorizes a payment.
 */
export default function HostingFirstInvoiceCheckout({
  subscriptionId,
  client,
  stripeContext,
  stripe,
  isAccountSessionCurrent,
}: Props) {
  const queryId = useId();
  const queryClient = useQueryClient();
  const queryKey = ['hosting-first-invoice', queryId, subscriptionId] as const;
  const [accepted, setAccepted] = useState<FirstInvoice | null>(null);
  const [email, setEmail] = useState('');
  const [secret, setSecret] = useState('');
  const [notice, setMessage] = useState<
    string | { failedPreflightRead: number; afterAuthentication?: true }
  >('');
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState(false);
  const [stripeActionPending, setStripeActionPending] = useState(false);
  const [dispatchedOperation, setDispatchedOperation] = useState<Pick<
    Attempt,
    'invoice' | 'requestId'
  > | null>(null);
  const [evidenceReady, setEvidenceReady] = useState(false);
  const [unresolvedReauthentication, setUnresolvedReauthentication] =
    useState<Pick<Attempt, 'invoice' | 'requestId'> | null>(null);
  const [openingProofConflict, setOpeningProofConflict] = useState<{
    attempt: Attempt;
    priorReadCount: number;
  } | null>(null);
  const [held, setHeld] = useState(false);
  const [statusOnly, setStatusOnly] = useState(false);
  const [renewing, setRenewing] = useState(false);
  const [closed, setClosed] = useState(false);
  const checkoutHeading = useRef<HTMLHeadingElement>(null);
  const focusCheckoutHeading = useRef(false);
  const renewalEmail = useRef<HTMLInputElement>(null);
  const lastAuthorizationFocus = useRef<HTMLElement | null>(null);
  const [renewalFocusRequest, setRenewalFocusRequest] = useState(0);
  useLayoutEffect(() => {
    if (renewalFocusRequest > 0) renewalEmail.current?.focus();
  }, [renewalFocusRequest]);
  useLayoutEffect(() => {
    if (!focusCheckoutHeading.current) return;
    focusCheckoutHeading.current = false;
    checkoutHeading.current?.focus();
  }, [closed]);
  const [now, setNow] = useState(Date.now);
  const attempt = useRef<Attempt | null>(null);
  const locked = useRef(false);
  const operation = useRef(0);
  const closedOperation = useRef<number | null>(null);
  const mounted = useRef(true);
  const currentStripe = useRef({ context: stripeContext, stripe });

  useLayoutEffect(() => {
    const current = currentStripe.current;
    if (
      current.context !== stripeContext ||
      (current.stripe !== null && current.stripe !== stripe)
    ) {
      currentStripe.current = { context: stripeContext, stripe };
    } else {
      // A first load may finish in flight; replacing its context or handle
      // invalidates the old binding even if that context or handle returns.
      current.stripe = stripe;
    }
  }, [stripeContext, stripe]);

  useLayoutEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      operation.current += 1;
      attempt.current = null;
    };
  }, []);

  useEffect(() => {
    const tick = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(tick);
  }, []);

  const query = useQuery({
    // Per-mount cache scope prevents another session's owner projection reuse.
    queryKey,
    queryFn: ({ signal }) => client.read(subscriptionId, signal),
    staleTime: 0,
    gcTime: 0,
    retry: false,
    // Never queue a consent-triggered preflight for automatic dispatch on reconnect.
    // The session transport bounds the actual request, including network failure.
    networkMode: 'always',
    refetchOnWindowFocus: true,
    enabled: (current) =>
      !closed ||
      (pending && !statusOnly) ||
      current.state.data?.state === 'RECONCILING',
    refetchInterval: (current) =>
      current.state.data?.state === 'RECONCILING' ||
      (!statusOnly &&
        current.state.data?.state === 'AWAITING_PAYMENT' &&
        now < Date.parse(current.state.data.expiresAt) &&
        (pending ||
          (!closed &&
            (current.state.data?.confirmationRequestId ||
              current.state.data?.preRowOriginalRequestId))))
        ? 3000
        : false,
  });

  const invoice = query.data;
  const conflictRead = openingProofConflict
    ? queryClient.getQueryState(queryKey)
    : undefined;
  const hasFreshConflictRead = Boolean(
    openingProofConflict &&
    query.isSuccess &&
    !query.isFetching &&
    conflictRead?.status === 'success' &&
    conflictRead.dataUpdateCount > openingProofConflict.priorReadCount
  );
  const canRetryOpeningProof = Boolean(
    openingProofConflict &&
    hasFreshConflictRead &&
    canRetryUnretainedOpeningProof(invoice, openingProofConflict.attempt)
  );
  // Unlike payment/credential notices, this message belongs to one failed status read.
  const message = openingProofConflict
    ? canRetryOpeningProof
      ? unretainedOpeningProofNotice
      : hasFreshConflictRead
        ? refusedOpeningProofNotice
        : 'Account status is unknown. Check it again before retrying your original authentication.'
    : typeof notice === 'string'
      ? notice
      : query.isError && query.errorUpdateCount === notice.failedPreflightRead
        ? notice.afterAuthentication
          ? 'The Account status check did not finish successfully. Check status before resuming this confirmation. No new confirmation was sent.'
          : 'The latest Account status check failed. Check Account status before authorizing. No new confirmation was sent.'
        : '';
  const committed = invoice?.state === 'COMMITTED' && !query.isError;
  const canceled = invoice?.state === 'CANCELED';
  const awaitingPayment = invoice?.state === 'AWAITING_PAYMENT';
  const reconciling = invoice?.state === 'RECONCILING';
  const operatorReconciliation =
    invoice?.state === 'OPERATOR_RECONCILIATION_REQUIRED';
  const nonAuthorizing = invoice !== undefined && !awaitingPayment;
  useLayoutEffect(() => {
    if (nonAuthorizing) operation.current += 1;
  }, [nonAuthorizing]);
  const paymentAvailable = stripe !== null;
  const expired = invoice ? now >= Date.parse(invoice.expiresAt) : true;
  const consented = Boolean(
    invoice && accepted && sameCharge(invoice, accepted) && !expired
  );
  const recovering = Boolean(
    pending ||
    invoice?.confirmationRequestId ||
    invoice?.preRowOriginalRequestId
  );
  const preRowOriginal =
    invoice &&
    invoice.confirmationRequestId === null &&
    invoice.authorizationVersion === 0 &&
    invoice.preRowOriginalRequestId
      ? { invoice, requestId: invoice.preRowOriginalRequestId }
      : null;

  const canRetryExactReauthentication = Boolean(
    !statusOnly &&
    preRowOriginal &&
    unresolvedReauthentication &&
    preRowOriginal.requestId === unresolvedReauthentication.requestId &&
    sameCharge(preRowOriginal.invoice, unresolvedReauthentication.invoice)
  );

  const hasUnresolvedFollowupProof = Boolean(
    unresolvedReauthentication &&
    invoice &&
    invoice.confirmationRequestId === unresolvedReauthentication.requestId &&
    unresolvedReauthentication.invoice.confirmationRequestId ===
      unresolvedReauthentication.requestId &&
    sameCharge(invoice, unresolvedReauthentication.invoice)
  );

  // Reload never authorizes provider work. Renewal requires a separate explicit owner action.
  const readOnlyRecovery =
    stripeActionPending ||
    held ||
    (openingProofConflict !== null && !canRetryOpeningProof) ||
    Boolean(
      (invoice?.confirmationRequestId || preRowOriginal) &&
      !evidenceReady &&
      !canRetryExactReauthentication &&
      !renewing
    );
  const authorizationFormVisible =
    !closed &&
    invoice !== undefined &&
    !query.isError &&
    awaitingPayment &&
    paymentAvailable &&
    !readOnlyRecovery;
  useLayoutEffect(() => {
    const focused = lastAuthorizationFocus.current;
    if (authorizationFormVisible || !focused) return;
    lastAuthorizationFocus.current = null;
    if (!focused.isConnected && document.activeElement === document.body)
      checkoutHeading.current?.focus();
  }, [authorizationFormVisible]);

  const retainedOperationMatchesAttempt = Boolean(
    dispatchedOperation &&
    invoice &&
    (invoice.confirmationRequestId === dispatchedOperation.requestId ||
      preRowOriginal?.requestId === dispatchedOperation.requestId) &&
    sameCharge(dispatchedOperation.invoice, invoice)
  );
  const canRenewAuthorization = Boolean(
    !statusOnly &&
    !stripeActionPending &&
    !expired &&
    paymentAvailable &&
    awaitingPayment &&
    (invoice?.confirmationRequestId || preRowOriginal) &&
    (!dispatchedOperation || retainedOperationMatchesAttempt)
  );

  function renewAuthorization() {
    if (locked.current || busy || query.isError || !canRenewAuthorization)
      return;
    const requestId =
      preRowOriginal?.requestId ?? invoice?.confirmationRequestId;
    if (!invoice || !requestId) return;
    setOpeningProofConflict(null);
    setUnresolvedReauthentication(null);
    attempt.current = {
      invoice,
      attemptDeadline: attemptDeadline(invoice),
      requestId,
      authorizationRequestId: crypto.randomUUID(),
      reauthenticationRequestId: crypto.randomUUID(),
      dispatched: false,
    };
    setAccepted(null);
    setEvidenceReady(false);
    setHeld(false);
    setRenewing(true);
    setRenewalFocusRequest((request) => request + 1);
    setEmail('');
    setSecret('');
    setMessage(
      'Review this same invoice and authorize it again with fresh primary authentication. A previously claimed payment command will not be resent.'
    );
  }

  function close() {
    if (locked.current) closedOperation.current = operation.current;
    operation.current += 1;
    focusCheckoutHeading.current = true;
    setClosed(true);
    setSecret('');
    setEmail('');
    setAccepted(null);
    // Closing is local dismissal, never a provider cancel/refund operation.
  }

  async function submit() {
    // A ref, not only a disabled button, excludes same-turn duplicate clicks.
    if (
      locked.current ||
      !paymentAvailable ||
      !awaitingPayment ||
      query.isError ||
      !invoice ||
      !accepted ||
      !consented ||
      committed ||
      canceled ||
      readOnlyRecovery
    )
      return;
    locked.current = true;
    setBusy(true);
    const currentOperation = ++operation.current;
    const active = () => operation.current === currentOperation;
    const submittedStripe = currentStripe.current;
    const credentials = { email, secret };
    let preflightCompleted = false;
    let awaitingReauthentication = false;
    let submittedAttempt: Attempt | null = null;
    let attemptBeforeDispatch: Attempt | null = null;
    let awaitingPaymentResponse = false;
    let reauthenticationAttempt: Attempt | null = null;
    const locallyClosed = () =>
      mounted.current &&
      closedOperation.current !== null &&
      closedOperation.current >= currentOperation;
    setSecret('');
    setMessage('Checking the current Account invoice before confirmation.');

    try {
      const current = await query.refetch({ throwOnError: true });
      preflightCompleted = true;
      if (!active()) return;
      const latest = current.data;
      if (latest && latest.state !== 'AWAITING_PAYMENT') return;
      if (
        !latest ||
        !sameCharge(latest, accepted) ||
        Date.now() >= Date.parse(latest.expiresAt)
      ) {
        setAccepted(null);
        setEvidenceReady(false);
        if (attempt.current?.dispatched) {
          attempt.current.evidenceId = undefined;
          setHeld(true);
          setRenewing(false);
          setMessage(
            'The invoice changed or expired after confirmation was sent. Check Account status. Renewal requires the same retained operation and invoice version. No new charge was requested.'
          );
        } else {
          attempt.current = null;
          setMessage(
            'The invoice changed or expired. Review the current details again.'
          );
        }
        return;
      }
      if (openingProofConflict) {
        if (
          attempt.current !== openingProofConflict.attempt ||
          !canRetryUnretainedOpeningProof(latest, openingProofConflict.attempt)
        ) {
          setAccepted(null);
          return;
        }
        setOpeningProofConflict(null);
      }
      let retained = attempt.current;
      if (retained && !sameCharge(retained.invoice, latest)) {
        // Never turn an uncertain old charge into a replacement confirmation.
        if (retained.dispatched) {
          attempt.current = { ...retained, evidenceId: undefined };
          setAccepted(null);
          setEvidenceReady(false);
          setHeld(true);
          setRenewing(false);
          setMessage(
            'The invoice fence changed after confirmation was sent. Check Account status. Renewal requires the same retained operation and invoice version. No new charge was requested.'
          );
          return;
        }
        retained = null;
      }
      if (
        renewing &&
        (!retained ||
          (!latest.confirmationRequestId && !latest.preRowOriginalRequestId))
      ) {
        attempt.current = retained?.dispatched
          ? { ...retained, evidenceId: undefined }
          : null;
        setHeld(true);
        setRenewing(false);
        setAccepted(null);
        setEvidenceReady(false);
        setMessage(
          'Account no longer exposes the original operation. Check its status before renewing authorization.'
        );
        return;
      }
      if (!retained) {
        if (latest.confirmationRequestId || latest.preRowOriginalRequestId) {
          setHeld(true);
          setRenewing(false);
          setAccepted(null);
          setMessage(
            'Account retained an existing confirmation. Review and explicitly renew authorization to resume this same invoice.'
          );
          return;
        }
        retained = {
          invoice: latest,
          attemptDeadline: attemptDeadline(latest),
          requestId: crypto.randomUUID(),
          reauthenticationRequestId: crypto.randomUUID(),
          dispatched: false,
        };
        attempt.current = retained;
      }
      const preRowRenewal = retained.invoice.authorizationVersion === 0;
      const retainedRequestId = retained.requestId;
      if (
        [latest.preRowOriginalRequestId, latest.confirmationRequestId].some(
          (requestId) => requestId !== null && requestId !== retainedRequestId
        )
      ) {
        if (!retained.dispatched) {
          attempt.current = null;
          setUnresolvedReauthentication(null);
        }
        setHeld(true);
        setRenewing(false);
        setAccepted(null);
        setEvidenceReady(false);
        setMessage(
          'Account retained a different original operation. Review its status before explicitly renewing authorization.'
        );
        return;
      }
      if (
        retained.authorizationRequestId &&
        !retained.dispatched &&
        (latest.confirmationRequestId !==
          (preRowRenewal ? null : retained.requestId) ||
          latest.authorizationVersion !==
            retained.invoice.authorizationVersion ||
          (preRowRenewal &&
            latest.preRowOriginalRequestId !== retained.requestId))
      ) {
        attempt.current = null;
        setHeld(true);
        setRenewing(false);
        setEvidenceReady(false);
        setAccepted(null);
        setMessage(
          'Account retained a confirmation while you were reviewing this invoice. Check its status and explicitly renew the current authorization.'
        );
        return;
      }
      if (!retained.evidenceId) {
        setMessage(
          'Verifying your primary authentication for this exact charge.'
        );
        awaitingReauthentication = true;
        reauthenticationAttempt = retained;
        const proof = await client
          .reauthenticate(subscriptionId, {
            requestId: retained.reauthenticationRequestId,
            confirmationRequestId:
              retained.authorizationRequestId ?? retained.requestId,
            billingBinding: {
              originalRequestId: retained.requestId,
              expectedRowVersion: retained.invoice.expectedRowVersion,
              expectedAuthorizationVersion:
                retained.invoice.authorizationVersion,
              acceptedTupleDigest: retained.invoice.tupleDigest,
              invoiceExpiresAt: retained.invoice.expiresAt,
              authorizationPurpose: !retained.authorizationRequestId
                ? 'INITIAL_CONFIRMATION'
                : retained.invoice.authorizationVersion === 0
                  ? 'PRE_ROW_RENEWAL'
                  : 'FOLLOWUP_RENEWAL',
            },
            ...credentials,
          })
          .finally(() => {
            credentials.email = '';
            credentials.secret = '';
          });
        awaitingReauthentication = false;
        if (attempt.current !== retained) return;
        retained = { ...retained, evidenceId: proof.evidenceId };
        attempt.current = retained;
        setEvidenceReady(true);
        setUnresolvedReauthentication(null);
        if (!active()) return;
      }
      // Cached success is not current while the Account read is in flight.
      if (queryClient.getQueryState(queryKey)?.fetchStatus === 'fetching') {
        await query.refetch({ cancelRefetch: false });
        if (!active() || attempt.current !== retained) return;
      }
      const paymentStatus = queryClient.getQueryState(queryKey);
      if (
        paymentStatus?.status !== 'success' ||
        paymentStatus.fetchStatus !== 'idle'
      ) {
        setMessage({
          failedPreflightRead: paymentStatus?.errorUpdateCount ?? 0,
          afterAuthentication: true,
        });
        return;
      }
      if (
        Date.now() >= Date.parse(latest.expiresAt) ||
        !(performance.now() < retained.attemptDeadline)
      ) {
        setAccepted(null);
        setMessage('The invoice expired. No new confirmation was sent.');
        return;
      }
      if (
        currentStripe.current !== submittedStripe ||
        !submittedStripe.stripe
      ) {
        setAccepted(null);
        setMessage(
          'Stripe authentication is unavailable. Only Account status is available.'
        );
        return;
      }
      const observed = queryClient.getQueryData<FirstInvoice>(queryKey);
      const lastObservedRequestId =
        latest.confirmationRequestId ?? latest.preRowOriginalRequestId;
      const observedRequestId =
        observed?.confirmationRequestId ?? observed?.preRowOriginalRequestId;
      // A lost exact reply may already have committed the next version.
      // Only an already-dispatched operation may read back that version with
      // the original consent and proof; a fresh write keeps the strict guard.
      const handoffAuthorizationVersion =
        retained.invoice.authorizationVersion + 1;
      const exactRetainedReplay =
        retained.dispatched &&
        observed?.confirmationRequestId === retained.requestId &&
        observed.authorizationVersion === handoffAuthorizationVersion;
      if (
        !observed ||
        observed.state !== 'AWAITING_PAYMENT' ||
        !sameCharge(observed, retained.invoice) ||
        (!exactRetainedReplay &&
          observed.authorizationVersion !==
            retained.invoice.authorizationVersion) ||
        (lastObservedRequestId !== null &&
          observedRequestId !== lastObservedRequestId) ||
        (observedRequestId != null && observedRequestId !== retained.requestId)
      ) {
        attempt.current = { ...retained, evidenceId: undefined };
        setAccepted(null);
        setEvidenceReady(false);
        setHeld(true);
        setRenewing(false);
        setMessage(
          'Account status changed while authentication was in progress. Check status and review the current authorization before sending a confirmation.'
        );
        return;
      }
      const evidenceId = retained.evidenceId;
      credentials.email = '';
      credentials.secret = '';
      if (!evidenceId) return;
      attemptBeforeDispatch = retained;
      retained = { ...retained, dispatched: true };
      attempt.current = retained;
      submittedAttempt = retained;
      setDispatchedOperation({
        invoice: retained.invoice,
        requestId: retained.requestId,
      });
      setPending(true);
      setMessage(
        'Confirmation requested. Account has not confirmed payment completion.'
      );
      const consent = {
        requestId: retained.requestId,
        expectedRowVersion: retained.invoice.expectedRowVersion,
        reauthenticationEvidenceId: evidenceId,
        acceptedTupleDigest: retained.invoice.tupleDigest,
        acceptCharge: true as const,
      };
      awaitingPaymentResponse = true;
      const handoff = retained.authorizationRequestId
        ? await client.renew(subscriptionId, latest.paymentIntentId, {
            ...consent,
            authorizationRequestId: retained.authorizationRequestId,
            expectedAuthorizationVersion: retained.invoice.authorizationVersion,
          })
        : await client.confirm(subscriptionId, latest.paymentIntentId, consent);
      awaitingPaymentResponse = false;
      const statusOnlyOutcome =
        handoff.status === 'AUTHORIZED_NOT_CONFIRMED' ||
        handoff.status === 'requires_confirmation' ||
        handoff.status === 'requires_payment_method';
      if (
        !active() &&
        !(mounted.current && attempt.current === retained && statusOnlyOutcome)
      ) {
        if (
          mounted.current &&
          closedOperation.current === currentOperation &&
          attempt.current === retained &&
          (handoff.status === 'processing' ||
            handoff.status === 'succeeded' ||
            handoff.status === 'requires_action')
        ) {
          // A closed checkout still needs the authoritative outcome, even when
          // the original expiry has already stopped unpaid polling.
          await query.refetch();
        }
        return;
      }
      if (
        handoff.status === 'AUTHORIZED_NOT_CONFIRMED' ||
        handoff.status === 'requires_confirmation'
      ) {
        setHeld(true);
        setRenewing(false);
        setAccepted(null);
        setMessage(
          'Account retained the authorization, but provider confirmation is unresolved. Check Account status before explicitly renewing the same operation. No replacement charge was requested.'
        );
      } else if (handoff.status === 'requires_payment_method') {
        setStatusOnly(true);
        setHeld(true);
        setRenewing(false);
        setEvidenceReady(false);
        setAccepted(null);
        setMessage(
          'The payment method was refused. Check Account status for this same invoice. No replacement payment or charge was requested.'
        );
      } else if (handoff.status === 'requires_action' && handoff.clientSecret) {
        // Join a bounded in-flight status check. Its last successful data
        // cannot authorize starting Stripe while a newer read is pending.
        if (queryClient.getQueryState(queryKey)?.fetchStatus === 'fetching') {
          await query.refetch({ cancelRefetch: false });
          if (!active()) {
            if (
              mounted.current &&
              closedOperation.current === currentOperation &&
              attempt.current === retained
            ) {
              // The joined read may have observed the invoice before handoff.
              await query.refetch();
            }
            return;
          }
        }
        const latestBeforeStripe =
          queryClient.getQueryData<FirstInvoice>(queryKey);
        const handoffStatus = queryClient.getQueryState(queryKey);
        if (
          handoffStatus?.status !== 'success' ||
          handoffStatus.fetchStatus !== 'idle'
        ) {
          if (handoffStatus?.status === 'error')
            setMessage(
              'Stripe authentication did not start because the Account status check failed. Check Account status, then resume only this same operation if it is still available.'
            );
          return;
        }
        if (latestBeforeStripe?.state !== 'AWAITING_PAYMENT') return;
        const latestOperationId =
          latestBeforeStripe.confirmationRequestId ??
          latestBeforeStripe.preRowOriginalRequestId;
        if (
          !sameCharge(latestBeforeStripe, retained.invoice) ||
          latestBeforeStripe.authorizationVersion >
            handoffAuthorizationVersion ||
          (latestOperationId !== null &&
            latestOperationId !== retained.requestId) ||
          (latestBeforeStripe.authorizationVersion ===
            handoffAuthorizationVersion &&
            latestBeforeStripe.confirmationRequestId !== retained.requestId)
        ) {
          setHeld(true);
          setRenewing(false);
          setEvidenceReady(false);
          setAccepted(null);
          setMessage(
            'Account authorization changed. Check Account status and review the current authorization before starting payment authentication.'
          );
          return;
        }
        // The original deadline still applies if Account responded before it.
        if (
          Date.now() >= Date.parse(retained.invoice.expiresAt) ||
          !(performance.now() < retained.attemptDeadline)
        ) {
          setStatusOnly(true);
          setHeld(true);
          setRenewing(false);
          setEvidenceReady(false);
          setAccepted(null);
          setMessage(
            'The original checkout expired before Stripe authentication could start. Check Account status for this same invoice.'
          );
          await query.refetch();
          return;
        }
        const loadedStripe = submittedStripe.stripe;
        if (!loadedStripe || currentStripe.current !== submittedStripe) {
          setMessage(
            'Stripe authentication is unavailable. Check Account status before taking another action.'
          );
          await query.refetch();
          return;
        }
        if (!isAccountSessionCurrent()) {
          setStatusOnly(true);
          setHeld(true);
          setRenewing(false);
          setEvidenceReady(false);
          setAccepted(null);
          setMessage(
            'This Account sign-in ended before payment authentication could start. Sign in again to check the same invoice.'
          );
          return;
        }
        // The server already confirmed this exact intent. Never confirm/create another.
        setStripeActionPending(true);
        const clientSecret = handoff.clientSecret;
        const result = await (async () => {
          try {
            return await loadedStripe.handleNextAction({
              clientSecret,
            });
          } catch {
            // A thrown SDK result is just as unresolved as a returned error.
            // Never expose provider details or retry the confirmation.
            return undefined;
          } finally {
            setStripeActionPending(false);
            if (!active() && locallyClosed() && attempt.current === retained) {
              setHeld(true);
              setRenewing(false);
              setEvidenceReady(false);
              setAccepted(null);
              setMessage(
                'Stripe authentication ended. Check Account status for this same invoice.'
              );
              await query.refetch();
            }
          }
        })();
        if (!active()) return;
        setMessage(
          !result || result.error
            ? 'Stripe authentication was not completed. Check Account status or resume the same confirmation.'
            : 'Stripe authentication returned. Waiting for Account to verify and commit payment completion.'
        );
      } else {
        setMessage(
          'Waiting for Account to verify and commit payment completion.'
        );
      }
      await query.refetch();
    } catch (error) {
      const staleEvidenceRefusal =
        error instanceof FirstInvoiceError && [409, 410].includes(error.status);
      const dispatchedAfterClose =
        mounted.current &&
        closedOperation.current === currentOperation &&
        submittedAttempt !== null &&
        attempt.current === submittedAttempt;
      const refusalAfterClose = staleEvidenceRefusal && dispatchedAfterClose;
      if (
        awaitingPaymentResponse &&
        (active() || dispatchedAfterClose) &&
        submittedAttempt !== null &&
        attempt.current === submittedAttempt &&
        attemptBeforeDispatch !== null &&
        error instanceof FirstInvoiceError &&
        error.status === 429
      ) {
        // Gateway refused this invocation before Account. Restore only the
        // pre-send state; an earlier lost reply is still unresolved.
        attempt.current = attemptBeforeDispatch;
        setDispatchedOperation(dispatchedOperation);
        setPending(pending);
        setMessage(
          attemptBeforeDispatch.dispatched || dispatchedOperation !== null
            ? paymentRateLimitWithUncertaintyNotice
            : paymentRateLimitNotice
        );
        return;
      }
      const ambiguousPaymentResponse =
        !(error instanceof FirstInvoiceError) ||
        error.status === 0 ||
        error.status === 408 ||
        error.status >= 500;
      if (
        dispatchedAfterClose &&
        awaitingPaymentResponse &&
        ambiguousPaymentResponse
      ) {
        // Dispatch may have succeeded before the transport failed. Observe the
        // same invoice without changing its retained request or sending again.
        await query.refetch();
        return;
      }
      const sameUndispatchedProof =
        awaitingReauthentication &&
        reauthenticationAttempt !== null &&
        !reauthenticationAttempt.dispatched &&
        attempt.current === reauthenticationAttempt;
      if (
        sameUndispatchedProof &&
        (active() || locallyClosed()) &&
        error instanceof FirstInvoiceError &&
        error.status === 429
      ) {
        // Gateway refused this invocation before Account could receive it.
        // Leave any uncertainty from a prior attempt exactly as it was.
        setMessage(
          unresolvedReauthentication?.requestId ===
            reauthenticationAttempt?.requestId
            ? 'Too many authentication requests. Wait before retrying with the same secret or code. The earlier attempt is still unresolved.'
            : 'Too many authentication requests. Wait before trying again. This request did not reach Account.'
        );
        return;
      }
      const openingProofRetry =
        sameUndispatchedProof &&
        reauthenticationAttempt !== null &&
        !reauthenticationAttempt.authorizationRequestId &&
        unresolvedReauthentication?.requestId ===
          reauthenticationAttempt.requestId &&
        sameCharge(
          unresolvedReauthentication.invoice,
          reauthenticationAttempt.invoice
        );
      const definitiveProofRefusal =
        error instanceof FirstInvoiceError &&
        sameUndispatchedProof &&
        (error.status === 409 ||
          (error.status === 401 &&
            ['INVALID_CREDENTIALS', 'AUTH_INVALID_CREDENTIALS'].includes(
              error.code ?? ''
            )));
      const proofRefusalAfterClose =
        definitiveProofRefusal &&
        mounted.current &&
        closedOperation.current === currentOperation;
      const unresolvedAfterClose =
        awaitingReauthentication &&
        locallyClosed() &&
        reauthenticationAttempt !== null &&
        !reauthenticationAttempt.dispatched &&
        attempt.current === reauthenticationAttempt &&
        (!(error instanceof FirstInvoiceError) ||
          ![401, 403, 409, 410].includes(error.status));
      if (
        !active() &&
        !refusalAfterClose &&
        !proofRefusalAfterClose &&
        !unresolvedAfterClose
      )
        return;
      if (
        error instanceof FirstInvoiceError &&
        [401, 403].includes(error.status)
      ) {
        setAccepted(null);
        if (attempt.current?.dispatched) setHeld(true);
        if (error.code === 'AUTH_INVALID_CREDENTIALS') {
          setUnresolvedReauthentication(null);
          const failedAttempt = attempt.current;
          if (
            failedAttempt &&
            !failedAttempt.evidenceId &&
            !failedAttempt.dispatched
          ) {
            failedAttempt.reauthenticationRequestId = crypto.randomUUID();
          }
          setMessage(credentialRefusalNotice);
        } else if (error.code === 'INVALID_CREDENTIALS') {
          setUnresolvedReauthentication(null);
          if (!attempt.current?.dispatched) {
            attempt.current = null;
            setHeld(true);
            setRenewing(false);
            setEvidenceReady(false);
          }
          setMessage(
            'Account could not match this reauthentication retry to its original credentials. Check Account status before explicitly renewing authorization.'
          );
          await query.refetch();
        } else {
          setMessage(
            'The current control-ui session or billing-owner authority was refused. Sign in again through the account flow.'
          );
        }
      } else if (!preflightCompleted) {
        const status = queryClient.getQueryState(queryKey);
        if (status?.status === 'error') {
          setMessage({ failedPreflightRead: status.errorUpdateCount });
        }
      } else if (
        error instanceof FirstInvoiceError &&
        [409, 410].includes(error.status)
      ) {
        setAccepted(null);
        const failedAttempt = attempt.current;
        if (failedAttempt?.dispatched) {
          attempt.current = { ...failedAttempt, evidenceId: undefined };
          setHeld(true);
          setRenewing(false);
          setEvidenceReady(false);
        } else if (
          error.status === 409 &&
          (failedAttempt?.authorizationRequestId || openingProofRetry)
        ) {
          if (openingProofRetry && failedAttempt) {
            const refreshed = await query.refetch();
            if (
              (!active() && !locallyClosed()) ||
              attempt.current !== failedAttempt
            )
              return;
            if (!refreshed.isSuccess) {
              setOpeningProofConflict({
                attempt: failedAttempt,
                priorReadCount:
                  queryClient.getQueryState(queryKey)?.dataUpdateCount ?? 0,
              });
              setUnresolvedReauthentication(null);
              setRenewing(false);
              setEvidenceReady(false);
              return;
            }
            if (canRetryUnretainedOpeningProof(refreshed.data, failedAttempt)) {
              // Keep both request IDs. Any new authorization stays explicit.
              setUnresolvedReauthentication(null);
              setHeld(false);
              setRenewing(false);
              setEvidenceReady(false);
              setMessage(unretainedOpeningProofNotice);
              return;
            }
          }
          attempt.current = null;
          setUnresolvedReauthentication(null);
          setHeld(true);
          setRenewing(false);
          setEvidenceReady(false);
          setMessage(
            openingProofRetry
              ? refusedOpeningProofNotice
              : 'Account refused this renewal. Check the invoice status and explicitly renew the current authorization.'
          );
          if (!openingProofRetry) await query.refetch();
          return;
        }
        setMessage(
          'Account refused stale or expired checkout evidence. Refresh and review the invoice. Any earlier confirmation remains unresolved.'
        );
        await query.refetch();
      } else {
        const unresolved = attempt.current;
        if (awaitingReauthentication && unresolved && !unresolved.dispatched) {
          setUnresolvedReauthentication({
            invoice: unresolved.invoice,
            requestId: unresolved.requestId,
          });
        }
        setMessage(
          awaitingReauthentication
            ? 'Account may have saved your primary authentication. To retry, re-enter the same secret or code. If you no longer have it, check Account status and explicitly renew the original operation if available.'
            : 'The result is unknown. Check Account status or retry this same confirmation. Do not start another payment.'
        );
        if (
          unresolvedAfterClose ||
          (active() && awaitingPaymentResponse && ambiguousPaymentResponse)
        ) {
          // Polling may have stopped at invoice expiry; observe once, never resend.
          await query.refetch();
        }
      }
    } finally {
      credentials.email = '';
      credentials.secret = '';
      if (mounted.current && closedOperation.current === currentOperation) {
        setMessage((current) =>
          current ===
            'Checking the current Account invoice before confirmation.' ||
          current ===
            'Verifying your primary authentication for this exact charge.'
            ? ''
            : current
        );
      }
      locked.current = false;
      setStripeActionPending(false);
      setBusy(false);
    }
  }

  if (closed) {
    return (
      <Stack spacing={2}>
        <Typography
          component="h2"
          variant="body1"
          tabIndex={-1}
          ref={checkoutHeading}
        >
          Checkout closed. Closing does not cancel a confirmation already sent.
        </Typography>
        {((statusOnly && (!query.isSuccess || awaitingPayment)) ||
          message === paymentRateLimitNotice ||
          message === paymentRateLimitWithUncertaintyNotice) &&
          message && <Alert severity="warning">{message}</Alert>}
        {query.isError ? (
          <Alert severity="warning">
            The latest Account status check failed. Check again before relying
            on the previous result.
          </Alert>
        ) : (
          <Typography role="status">
            {committed
              ? 'Account confirmed and committed this first-invoice payment.'
              : canceled
                ? 'Account recorded this checkout as canceled.'
                : reconciling
                  ? 'Account is reconciling this payment.'
                  : operatorReconciliation
                    ? 'This payment requires operator reconciliation.'
                    : 'Account has not confirmed payment completion.'}
          </Typography>
        )}
        <Button
          disabled={query.isFetching}
          onClick={() => void query.refetch()}
        >
          Check Account status
        </Button>
        <Button
          disabled={busy && !stripeActionPending}
          onClick={() => {
            if (stripeActionPending) {
              setHeld(true);
              setRenewing(false);
              setEvidenceReady(false);
              setAccepted(null);
            }
            focusCheckoutHeading.current = true;
            setClosed(false);
          }}
        >
          {stripeActionPending ? 'Reopen status' : 'Resume checkout'}
        </Button>
      </Stack>
    );
  }

  return (
    <Box component="section" aria-label="Hosting first invoice checkout">
      <Stack spacing={2}>
        <Typography
          variant="h5"
          component="h2"
          tabIndex={-1}
          ref={checkoutHeading}
        >
          Hosting first invoice
        </Typography>
        {query.isPending && (
          <Typography role="status">Loading the owner invoice.</Typography>
        )}
        {query.isError && (
          <Alert severity="error">
            The owner invoice is unavailable. No payment completion is
            confirmed.
          </Alert>
        )}
        {invoice && !query.isError && (
          <>
            <Box component="dl" sx={{ m: 0, textAlign: 'left' }}>
              <dt>Subscription</dt>
              <dd>{invoice.subscriptionId}</dd>
              <dt>Invoice</dt>
              <dd>{invoice.invoiceId}</dd>
              <dt>Amount due now</dt>
              <dd>
                {formatFirstInvoiceAmount(invoice.amount, invoice.currency)} (
                {invoice.amount} minor units)
              </dd>
              <dt>Bound payment instrument</dt>
              <dd>{invoice.paymentInstrumentId}</dd>
              <dt>Existing payment intent</dt>
              <dd>{invoice.paymentIntentId}</dd>
              <dt>Checkout expires</dt>
              <dd>{invoice.expiresAt}</dd>
            </Box>
            {committed ? (
              <Alert severity="success">
                Account confirmed and committed this first-invoice payment.
              </Alert>
            ) : canceled ? (
              <Alert severity="info">
                Account recorded this checkout as canceled. Payment
                authorization is closed.
              </Alert>
            ) : reconciling || operatorReconciliation ? (
              <Alert severity="warning">
                {reconciling
                  ? 'Account is reconciling this payment. Check status for this same invoice.'
                  : 'This payment requires operator reconciliation. No payment action is available.'}
              </Alert>
            ) : awaitingPayment && paymentAvailable ? (
              <>
                <Alert severity="info">
                  {recovering && !statusOnly && !expired
                    ? 'A confirmation may already be in progress. Resume only this same invoice and payment intent. '
                    : ''}
                  Stripe or browser success does not activate hosting. Account
                  must verify provider evidence and commit completion.
                </Alert>
                {expired && (
                  <Alert severity="warning">
                    {stripeActionPending
                      ? 'This checkout has expired. No new authorization can start.'
                      : 'This checkout has expired. Only Account status recovery is available.'}
                  </Alert>
                )}
                {readOnlyRecovery ? (
                  <Alert severity="warning">
                    {expired && stripeActionPending ? (
                      'Check Account status after the open prompt closes.'
                    ) : statusOnly || stripeActionPending || expired ? (
                      <>
                        Only Account status is available for this invoice.
                        Authorization cannot be renewed.
                      </>
                    ) : dispatchedOperation &&
                      !retainedOperationMatchesAttempt ? (
                      <>
                        Account status does not confirm the original operation
                        and invoice version. Only status recovery is available.
                        Authorization cannot safely be renewed.
                      </>
                    ) : invoice.confirmationRequestId ? (
                      <>
                        Account retained an earlier confirmation. Only status
                        recovery is automatic. Explicit fresh authorization can
                        resume this same invoice, but cannot resend an uncertain
                        payment command.
                      </>
                    ) : preRowOriginal ? (
                      <>
                        Your earlier confirmation is unresolved. You can
                        explicitly renew authorization for this same invoice and
                        original payment operation.
                      </>
                    ) : (
                      <>
                        Your earlier confirmation is unresolved. Check Account
                        status for this same payment. Do not start another
                        payment. Authorization cannot safely be renewed yet.
                      </>
                    )}
                  </Alert>
                ) : (
                  <Stack
                    spacing={2}
                    onFocusCapture={(event) => {
                      if (event.target instanceof HTMLElement)
                        lastAuthorizationFocus.current = event.target;
                    }}
                    onBlurCapture={(event) => {
                      if (
                        event.relatedTarget instanceof Node &&
                        !event.currentTarget.contains(event.relatedTarget)
                      )
                        lastAuthorizationFocus.current = null;
                    }}
                  >
                    <TextField
                      label="Account email"
                      inputRef={renewalEmail}
                      type="email"
                      autoComplete="off"
                      value={email}
                      disabled={busy || expired || evidenceReady}
                      onChange={(event) => {
                        setEmail(event.target.value);
                        setMessage((current) =>
                          current === credentialRefusalNotice ? '' : current
                        );
                      }}
                      slotProps={{ htmlInput: { maxLength: 254 } }}
                    />
                    <TextField
                      label="Primary authentication secret"
                      type="password"
                      autoComplete="off"
                      value={secret}
                      disabled={busy || expired || evidenceReady}
                      onChange={(event) => {
                        setSecret(event.target.value);
                        setMessage((current) =>
                          current === credentialRefusalNotice ? '' : current
                        );
                      }}
                      helperText="Use the primary factor required by your account. It is sent only to Account over HTTPS. If you use email codes, request a fresh code in a connected text game client with a public world available: use WORLDS, then LOGIN &lt;email&gt;."
                      slotProps={{ htmlInput: { maxLength: 1024 } }}
                    />
                    <FormControlLabel
                      control={
                        <Checkbox
                          checked={consented}
                          disabled={busy || expired || query.isError}
                          onChange={(_, checked) =>
                            setAccepted(checked ? invoice : null)
                          }
                        />
                      }
                      label={`I authorize the exact ${formatFirstInvoiceAmount(invoice.amount, invoice.currency)} charge (${invoice.amount} minor units) for invoice ${invoice.invoiceId} using instrument ${invoice.paymentInstrumentId}.`}
                    />
                    <Button
                      variant="contained"
                      disabled={
                        busy ||
                        !consented ||
                        query.isError ||
                        (!evidenceReady && (!email.trim() || !secret))
                      }
                      onClick={() => void submit()}
                    >
                      {busy
                        ? 'Checking payment'
                        : recovering
                          ? 'Resume exact confirmation'
                          : 'Authorize first-invoice charge'}
                    </Button>
                  </Stack>
                )}
              </>
            ) : null}
          </>
        )}
        {awaitingPayment &&
          (stripeActionPending || (!query.isError && message)) && (
            <Typography role="status">
              {stripeActionPending
                ? expired
                  ? 'Complete the Stripe authentication prompt already open for this invoice.'
                  : 'Complete the Stripe authentication prompt for this invoice.'
                : message}
            </Typography>
          )}
        {query.isError &&
          !stripeActionPending &&
          message &&
          !committed &&
          !canceled && <Typography role="status">{message}</Typography>}
        <Stack direction="row" spacing={1}>
          {(readOnlyRecovery ||
            canRetryExactReauthentication ||
            hasUnresolvedFollowupProof) &&
            !committed &&
            !canceled &&
            !expired &&
            canRenewAuthorization && (
              <Button
                disabled={busy || query.isError}
                onClick={renewAuthorization}
              >
                Renew exact authorization
              </Button>
            )}
          <Button
            disabled={query.isFetching}
            onClick={() => void query.refetch()}
          >
            Check Account status
          </Button>
          <Button onClick={close}>Close checkout</Button>
        </Stack>
      </Stack>
    </Box>
  );
}
