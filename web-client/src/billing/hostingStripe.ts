import { loadStripe } from '@stripe/stripe-js/pure';
import type { Stripe } from '@stripe/stripe-js';

const stripeLoadWaitMs = 10_000;

/** No intent creation/confirmation capability is exposed to checkout. */
export interface HostingStripe {
  handleNextAction(options: {
    clientSecret: string;
  }): ReturnType<Stripe['handleNextAction']>;
}

/** Call from the real control-ui composition with its public Stripe key. */
export async function loadHostingStripe(
  publishableKey: string
): Promise<HostingStripe> {
  if (!/^pk_(test|live)_[A-Za-z0-9]+$/.test(publishableKey)) {
    throw new Error('A Stripe publishable key is required.');
  }
  const cutoff = performance.now() + stripeLoadWaitMs;
  const timedOut = () =>
    new Error('Stripe authentication took too long to load.');
  let deadline: ReturnType<typeof setTimeout> | undefined;
  try {
    // A local deadline only limits the checkout's wait; the underlying Stripe.js
    // script request may still finish. A late result must not re-enable this load.
    const stripe = await Promise.race([
      loadStripe(publishableKey),
      new Promise<never>((_, reject) => {
        deadline = setTimeout(() => reject(timedOut()), stripeLoadWaitMs);
      }),
    ]);
    if (performance.now() >= cutoff) throw timedOut();
    if (!stripe) throw new Error('Stripe authentication is unavailable.');
    return { handleNextAction: (options) => stripe.handleNextAction(options) };
  } finally {
    if (deadline !== undefined) clearTimeout(deadline);
  }
}
