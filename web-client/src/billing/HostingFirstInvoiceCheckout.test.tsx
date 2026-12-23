// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import {
  onlineManager,
  QueryClient,
  QueryClientProvider,
} from '@tanstack/react-query';
import type { PaymentIntent, Stripe } from '@stripe/stripe-js';
import { loadStripe } from '@stripe/stripe-js/pure';
import HostingFirstInvoiceCheckout from './HostingFirstInvoiceCheckout';
import {
  FirstInvoiceError,
  type FirstInvoice,
  type FirstInvoiceClient,
} from '../api/hostingFirstInvoice';
import { loadHostingStripe, type HostingStripe } from './hostingStripe';

vi.mock('@stripe/stripe-js/pure', () => ({ loadStripe: vi.fn() }));

const initial: FirstInvoice = {
  subscriptionId: '11111111-1111-4111-8111-111111111111',
  invoiceId: 'in_existing',
  paymentIntentId: 'pi_existing',
  paymentInstrumentId: '22222222-2222-4222-8222-222222222222',
  amount: '1299',
  currency: 'usd',
  tupleDigest: `sha256:${'a'.repeat(64)}`,
  expectedRowVersion: 3,
  state: 'AWAITING_PAYMENT',
  expiresAt: '2099-01-01T00:00:00Z',
  confirmationRequestId: null,
  preRowOriginalRequestId: null,
  authorizationVersion: 0,
};

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

function setup(
  value: FirstInvoice = initial,
  stripeAvailable = true,
  isAccountSessionCurrent = () => true
) {
  let current = value;
  let stripeContext = {};
  const client = {
    read: vi
      .fn<FirstInvoiceClient['read']>()
      .mockImplementation(async () => ({ ...current })),
    reauthenticate: vi
      .fn<FirstInvoiceClient['reauthenticate']>()
      .mockResolvedValue({
        evidenceId: '33333333-3333-4333-8333-333333333333',
      }),
    renew: vi.fn<FirstInvoiceClient['renew']>().mockResolvedValue({
      status: 'requires_action',
      clientSecret: 'pi_existing_secret_ephemeral',
    }),
    confirm: vi.fn<FirstInvoiceClient['confirm']>().mockResolvedValue({
      status: 'requires_action',
      clientSecret: 'pi_existing_secret_ephemeral',
    }),
  };
  const stripe = {
    handleNextAction: vi
      .fn<HostingStripe['handleNextAction']>()
      .mockResolvedValue({
        paymentIntent: {
          id: 'pi_existing',
          status: 'succeeded',
        } as PaymentIntent,
      }),
  };
  const queries = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  const view = render(
    <QueryClientProvider client={queries}>
      <HostingFirstInvoiceCheckout
        subscriptionId={initial.subscriptionId}
        client={client}
        stripeContext={stripeContext}
        isAccountSessionCurrent={isAccountSessionCurrent}
        stripe={stripeAvailable ? stripe : null}
      />
    </QueryClientProvider>
  );
  return {
    client,
    stripe,
    replaceStripe: (next: HostingStripe | null, context = stripeContext) => {
      stripeContext = context;
      view.rerender(
        <QueryClientProvider client={queries}>
          <HostingFirstInvoiceCheckout
            subscriptionId={initial.subscriptionId}
            client={client}
            stripeContext={stripeContext}
            isAccountSessionCurrent={isAccountSessionCurrent}
            stripe={next}
          />
        </QueryClientProvider>
      );
    },
    setCurrent: (next: FirstInvoice) => {
      current = next;
    },
  };
}

async function consent() {
  await screen.findByText('in_existing');
  fireEvent.change(screen.getByLabelText('Account email'), {
    target: { value: 'owner@example.com' },
  });
  fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
    target: { value: 'primary-secret' },
  });
  fireEvent.click(
    screen.getByRole('checkbox', {
      name: /USD 12\.99.*1299 minor units.*in_existing.*22222222-2222-4222-8222-222222222222/,
    })
  );
  return screen.getByRole('button', {
    name: /Authorize first-invoice charge|Resume exact confirmation/,
  });
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe('owner first-invoice checkout', () => {
  it.each([false, true])(
    'retains a payment-method refusal without retrying (closed: %s)',
    async (closed) => {
      // Only the manual check can add a read after the refusal refresh.
      vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
      const { client, stripe, setCurrent } = setup();
      const reply = deferred<{ status: string; clientSecret: string | null }>();
      client.confirm.mockReturnValue(reply.promise);
      fireEvent.click(await consent());
      await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
      if (closed) {
        fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
      }
      setCurrent({
        ...initial,
        confirmationRequestId: client.confirm.mock.calls[0][2].requestId,
        authorizationVersion: 1,
      });
      await act(async () => {
        reply.resolve({
          status: 'requires_payment_method',
          clientSecret: null,
        });
        await reply.promise;
      });
      await screen.findByText(/The payment method was refused/);
      if (!closed) {
        await screen.findByText(
          /Only Account status is available for this invoice/
        );
        expect(
          screen.queryByText(/Explicit fresh authorization can resume/)
        ).toBeNull();
        expect(screen.queryByText(/Resume only this same invoice/)).toBeNull();
      }
      expect(
        screen.queryByRole('button', { name: 'Renew exact authorization' })
      ).toBeNull();
      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(
        screen.queryByRole('button', {
          name: /Resume exact confirmation|Authorize first-invoice charge/,
        })
      ).toBeNull();
      const statusButton = screen.getByRole<HTMLButtonElement>('button', {
        name: 'Check Account status',
      });
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(3));
      await waitFor(() => expect(statusButton.disabled).toBe(false));
      const readsBeforeClick = client.read.mock.calls.length;
      await act(async () => {
        await vi.advanceTimersByTimeAsync(9_000);
      });
      expect(client.read).toHaveBeenCalledTimes(readsBeforeClick);
      if (closed) setCurrent({ ...initial, state: 'CANCELED' });
      fireEvent.click(statusButton);
      await waitFor(() =>
        expect(client.read).toHaveBeenCalledTimes(readsBeforeClick + 1)
      );
      if (closed) {
        await screen.findByText('Account recorded this checkout as canceled.');
        expect(screen.queryByText(/The payment method was refused/)).toBeNull();
      }
      expect(client.confirm).toHaveBeenCalledOnce();
    }
  );

  it('restores explicit original renewal after rejected reauthentication retry credentials', async () => {
    const original = '44444444-4444-4444-8444-444444444444';
    const { client } = setup({ ...initial, preRowOriginalRequestId: original });
    client.reauthenticate.mockRejectedValueOnce(
      new FirstInvoiceError(401, 'INVALID_CREDENTIALS')
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    expect(document.activeElement).toBe(screen.getByLabelText('Account email'));
    fireEvent.click(await consent());
    await screen.findByText(/could not match this reauthentication retry/);
    const oldRequest = client.reauthenticate.mock.calls[0][1].requestId;
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
    expect(client.reauthenticate.mock.calls[1][1].requestId).not.toBe(
      oldRequest
    );
    expect(client.renew.mock.calls[0][2].requestId).toBe(original);
    expect(client.confirm).not.toHaveBeenCalled();
  });

  it('moves keyboard focus to the new checkout heading on close and reopen', async () => {
    setup();
    await screen.findByText('in_existing');
    const close = screen.getByRole('button', { name: 'Close checkout' });
    close.focus();
    fireEvent.click(close);
    expect(document.activeElement).toBe(
      screen.getByRole('heading', { name: /Checkout closed/ })
    );
    const reopen = screen.getByRole('button', { name: 'Resume checkout' });
    reopen.focus();
    fireEvent.click(reopen);
    expect(document.activeElement).toBe(
      screen.getByRole('heading', { name: 'Hosting first invoice' })
    );
  });

  it('does not request old credentials if preflight finds a different confirmation', async () => {
    const { client, setCurrent } = setup();
    client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(0));
    fireEvent.click(await consent());
    await screen.findByText(
      /Account may have saved your primary authentication/
    );
    setCurrent({
      ...initial,
      confirmationRequestId: '44444444-4444-4444-8444-444444444444',
      authorizationVersion: 1,
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(
      screen.getByRole('button', { name: /Authorize first-invoice charge/ })
    );
    await screen.findByText(/Account retained a different original operation/);
    expect(client.reauthenticate).toHaveBeenCalledOnce();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(
      screen.getByRole('button', { name: 'Renew exact authorization' })
    ).toBeTruthy();
  });

  it.each([0, 408])(
    'keeps an unresolved exact reauthentication recoverable after matching Account status (%i)',
    async (status) => {
      const { client, setCurrent } = setup();
      client.reauthenticate.mockRejectedValueOnce(
        new FirstInvoiceError(status)
      );
      fireEvent.click(await consent());
      await screen.findByText(
        /Account may have saved your primary authentication/
      );
      const first = client.reauthenticate.mock.calls[0][1];
      setCurrent({
        ...initial,
        preRowOriginalRequestId: first.confirmationRequestId,
      });
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      const retry = await screen.findByRole('button', {
        name: 'Resume exact confirmation',
      });
      expect((retry as HTMLButtonElement).disabled).toBe(true);
      expect(
        screen.getByText(/Account may have saved your primary authentication/)
      ).toBeTruthy();
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'primary-secret' },
      });
      fireEvent.click(retry);
      await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
      expect(client.reauthenticate.mock.calls[1][1]).toEqual(first);
      expect(client.confirm.mock.calls[0][2].requestId).toBe(
        first.confirmationRequestId
      );
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it.each([
    [
      'OPERATOR_RECONCILIATION_REQUIRED',
      /This payment requires operator reconciliation/,
    ],
    ['RECONCILING', /Account is reconciling this payment/],
    ['CANCELED', /Account recorded this checkout as canceled/],
    ['COMMITTED', /Account confirmed and committed/],
  ] as const)(
    'does not start an older Stripe handoff after newer %s status',
    async (state, statusText) => {
      const { client, stripe, setCurrent } = setup();
      const reply = deferred<{ status: string; clientSecret: string }>();
      client.confirm.mockReturnValue(reply.promise);
      fireEvent.click(await consent());
      await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
      setCurrent({
        ...initial,
        state,
        confirmationRequestId: client.confirm.mock.calls[0][2].requestId,
        authorizationVersion: 1,
      });
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      await screen.findByText(statusText);
      await act(async () => {
        reply.resolve({ status: 'requires_action', clientSecret: 'fixture' });
        await reply.promise;
      });
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it('keeps Account status recovery read-only without Stripe', async () => {
    const { client, stripe } = setup(initial, false);
    await screen.findByText('in_existing');
    expect(screen.queryByLabelText('Account email')).toBeNull();
    expect(screen.queryByRole('checkbox')).toBeNull();
    const reads = client.read.mock.calls.length;
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(client.read).toHaveBeenCalledTimes(reads + 1));
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('can reopen status without launching another action while Stripe is outstanding', async () => {
    const { client, stripe } = setup();
    stripe.handleNextAction.mockReturnValue(new Promise(() => {}));
    fireEvent.click(await consent());
    await waitFor(() => expect(stripe.handleNextAction).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    fireEvent.click(screen.getByRole('button', { name: 'Reopen status' }));
    await screen.findByText(
      /Only Account status is available for this invoice/
    );
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Renew exact authorization' })
    ).toBeNull();
    const reads = client.read.mock.calls.length;
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(client.read).toHaveBeenCalledTimes(reads + 1));
    expect(stripe.handleNextAction).toHaveBeenCalledOnce();
  });

  it('keeps the open Stripe prompt instruction alongside a failed status read', async () => {
    const { client, stripe } = setup();
    stripe.handleNextAction.mockReturnValue(new Promise(() => {}));
    fireEvent.click(await consent());
    await screen.findByText(/Complete the Stripe authentication prompt/);
    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText(/The owner invoice is unavailable/);
    expect(
      screen.getByText(/Complete the Stripe authentication prompt/)
    ).toBeTruthy();
    expect(stripe.handleNextAction).toHaveBeenCalledOnce();
  });

  it('distinguishes expiry from an authentication prompt already open', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const { client, stripe } = setup();
    const now = vi.spyOn(Date, 'now');
    stripe.handleNextAction.mockReturnValue(new Promise(() => {}));
    fireEvent.click(await consent());
    await screen.findByText(/Complete the Stripe authentication prompt/);

    now.mockReturnValue(Date.parse(initial.expiresAt));
    await act(async () => vi.advanceTimersByTimeAsync(1000));
    expect(
      screen.getByText(
        'This checkout has expired. No new authorization can start.'
      )
    ).toBeTruthy();
    expect(
      screen.getByText(
        'Complete the Stripe authentication prompt already open for this invoice.'
      )
    ).toBeTruthy();
    expect(
      screen.getByText('Check Account status after the open prompt closes.')
    ).toBeTruthy();
    expect(
      screen.queryByRole('button', { name: 'Renew exact authorization' })
    ).toBeNull();
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).toHaveBeenCalledOnce();
  });

  it.each([false, true])(
    'clears the Stripe prompt before Account status resolves (closed: %s)',
    async (closed) => {
      const { client, stripe } = setup();
      const stripeReply =
        deferred<Awaited<ReturnType<HostingStripe['handleNextAction']>>>();
      stripe.handleNextAction.mockReturnValue(stripeReply.promise);
      fireEvent.click(await consent());
      await screen.findByText(/Complete the Stripe authentication prompt/);
      if (closed) {
        fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
        fireEvent.click(screen.getByRole('button', { name: 'Reopen status' }));
      }
      expect(
        screen.getByText(/Complete the Stripe authentication prompt/)
      ).toBeTruthy();

      const reads = client.read.mock.calls.length;
      const accountReply = deferred<FirstInvoice>();
      client.read.mockReturnValueOnce(accountReply.promise);
      await act(async () => {
        stripeReply.resolve({
          error: { type: 'api_error', message: 'private fixture' },
        });
        await stripeReply.promise;
      });
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(reads + 1));
      expect(
        screen.queryByText(/Complete the Stripe authentication prompt/)
      ).toBeNull();
      expect(
        screen.getByRole<HTMLButtonElement>('button', {
          name: 'Check Account status',
        }).disabled
      ).toBe(true);
      for (const action of screen.queryAllByRole<HTMLButtonElement>('button', {
        name: /Checking payment|Authorize first-invoice charge|Resume exact confirmation|Renew exact authorization/,
      })) {
        expect(action.disabled).toBe(true);
      }
      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();

      await act(async () => {
        accountReply.resolve({
          ...initial,
          state: 'COMMITTED',
          authorizationVersion: 1,
          confirmationRequestId: client.confirm.mock.calls[0][2].requestId,
        });
        await accountReply.promise;
      });
      await screen.findByText(/Account confirmed and committed/);
      expect(stripe.handleNextAction).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it('keeps the exact opening proof retry after local close and response loss', async () => {
    const { client, setCurrent } = setup();
    let refuse!: (error: FirstInvoiceError) => void;
    client.reauthenticate.mockReturnValueOnce(
      new Promise((_, reject) => {
        refuse = reject;
      })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
    const prior = client.reauthenticate.mock.calls[0][1];
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    setCurrent({
      ...initial,
      preRowOriginalRequestId: prior.confirmationRequestId,
    });
    await act(async () => {
      refuse(new FirstInvoiceError(0));
    });
    const reopen = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Resume checkout',
    });
    await waitFor(() => expect(reopen.disabled).toBe(false));
    fireEvent.click(reopen);
    await screen.findByText(
      /Account may have saved your primary authentication/
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(
      (
        screen.getByLabelText(
          'Primary authentication secret'
        ) as HTMLInputElement
      ).value
    ).toBe('');
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    expect(client.reauthenticate.mock.calls[1][1]).toEqual(prior);
    expect(client.renew).not.toHaveBeenCalled();
  });

  it.each([
    [401, true],
    [409, true],
    [409, false],
  ] as const)(
    'retires a refused exact opening proof (status: %s, closed: %s)',
    async (status, closed) => {
      const { client, setCurrent } = setup();
      client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(0));
      fireEvent.click(await consent());
      await screen.findByText(
        /Account may have saved your primary authentication/
      );
      const original = client.reauthenticate.mock.calls[0][1];
      setCurrent({
        ...initial,
        preRowOriginalRequestId: original.confirmationRequestId,
      });

      let refuse!: (error: FirstInvoiceError) => void;
      client.reauthenticate.mockReturnValueOnce(
        new Promise((_, reject) => {
          refuse = reject;
        })
      );
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      const retry = await screen.findByRole('button', {
        name: 'Resume exact confirmation',
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'primary-secret' },
      });
      fireEvent.click(retry);
      await waitFor(() =>
        expect(client.reauthenticate).toHaveBeenCalledTimes(2)
      );
      expect(client.reauthenticate.mock.calls[1][1]).toEqual(original);

      if (closed)
        fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
      await act(async () => {
        refuse(
          new FirstInvoiceError(
            status,
            status === 401 ? 'INVALID_CREDENTIALS' : undefined
          )
        );
      });
      if (closed) {
        const reopen = screen.getByRole<HTMLButtonElement>('button', {
          name: 'Resume checkout',
        });
        await waitFor(() => expect(reopen.disabled).toBe(false));
        fireEvent.click(reopen);
      }

      await screen.findByText(
        status === 401
          ? /could not match this reauthentication retry/
          : /Account refused this exact authentication retry/
      );
      expect(
        await screen.findByRole('button', { name: 'Renew exact authorization' })
      ).toBeTruthy();
      expect(
        screen.queryByText(/Account may have saved your primary authentication/)
      ).toBeNull();
      expect(
        screen.queryByRole('button', { name: 'Resume exact confirmation' })
      ).toBeNull();
      expect(client.confirm).not.toHaveBeenCalled();
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it('retains the exact opening attempt while the conflict status is unknown', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const { client, setCurrent, stripe } = setup();
    client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(0));
    fireEvent.click(await consent());
    await screen.findByText(
      /Account may have saved your primary authentication/
    );
    const original = client.reauthenticate.mock.calls[0][1];
    setCurrent({
      ...initial,
      preRowOriginalRequestId: original.confirmationRequestId,
    });
    let refuse!: (error: FirstInvoiceError) => void;
    client.reauthenticate.mockReturnValueOnce(
      new Promise((_, reject) => {
        refuse = reject;
      })
    );
    const readStatus = () =>
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
    readStatus();
    const retry = await screen.findByRole('button', {
      name: 'Resume exact confirmation',
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(retry);
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledTimes(2));
    expect(client.reauthenticate.mock.calls[1][1]).toEqual(original);

    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    await act(async () => refuse(new FirstInvoiceError(409)));
    await screen.findByText(/Account status is unknown/);
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(client.confirm).not.toHaveBeenCalled();

    setCurrent(initial);
    readStatus();
    await screen.findByText(
      /Account did not retain this opening authentication/
    );
    expect(client.reauthenticate).toHaveBeenCalledTimes(2);
    expect(client.confirm).not.toHaveBeenCalled();

    client.reauthenticate.mockRejectedValueOnce(
      new FirstInvoiceError(401, 'AUTH_INVALID_CREDENTIALS')
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledTimes(3));
    expect(client.reauthenticate.mock.calls[2][1]).toEqual(original);
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('hides the Stripe instruction while Account is reconciling, before and after Stripe settles', async () => {
    const { client, stripe, setCurrent } = setup();
    const reply =
      deferred<Awaited<ReturnType<HostingStripe['handleNextAction']>>>();
    stripe.handleNextAction.mockReturnValue(reply.promise);
    fireEvent.click(await consent());
    await screen.findByText(/Complete the Stripe authentication prompt/);
    setCurrent({
      ...initial,
      state: 'RECONCILING',
      authorizationVersion: 1,
      confirmationRequestId: client.confirm.mock.calls[0][2].requestId,
    });
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText(/Account is reconciling this payment/);
    expect(
      screen.queryByText(/Complete the Stripe authentication prompt/)
    ).toBeNull();
    await act(async () => {
      reply.resolve({ error: { type: 'api_error' } });
      await reply.promise;
    });
    expect(
      screen.queryByText(/Complete the Stripe authentication prompt/)
    ).toBeNull();
    expect(
      screen.getByText(/Account is reconciling this payment/)
    ).toBeTruthy();
  });

  it.each(['failed', 2, 3] as const)(
    'waits for an in-flight Account read before using a version-2 handoff (observed %s)',
    async (authorizationVersion) => {
      const requestId = '44444444-4444-4444-8444-444444444444';
      const original = {
        ...initial,
        confirmationRequestId: requestId,
        authorizationVersion: 1,
      };
      const { client, stripe, setCurrent } = setup(original);
      const reply = deferred<{ status: string; clientSecret: string }>();
      client.renew.mockReturnValueOnce(reply.promise);
      fireEvent.click(
        await screen.findByRole('button', { name: 'Renew exact authorization' })
      );
      fireEvent.click(await consent());
      await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
      expect(client.renew.mock.calls[0][2]).toMatchObject({
        requestId,
        expectedAuthorizationVersion: 1,
      });
      const status = deferred<void>();
      client.read.mockImplementationOnce(async () => {
        await status.promise;
        if (authorizationVersion === 'failed') throw new FirstInvoiceError(503);
        return { ...original, authorizationVersion };
      });
      const check = screen.getByRole<HTMLButtonElement>('button', {
        name: 'Check Account status',
      });
      fireEvent.click(check);
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(3));
      await act(async () => {
        reply.resolve({ status: 'requires_action', clientSecret: 'fixture' });
        await reply.promise;
      });
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      if (authorizationVersion === 'failed') {
        await act(async () => status.resolve());
        await screen.findByText(
          /Stripe authentication did not start because the Account status check failed/
        );
        expect(stripe.handleNextAction).not.toHaveBeenCalled();
      } else {
        const observed = { ...original, authorizationVersion };
        setCurrent(observed);
        await act(async () => status.resolve());
      }
      if (authorizationVersion === 2) {
        await waitFor(() =>
          expect(stripe.handleNextAction).toHaveBeenCalledOnce()
        );
      } else if (authorizationVersion === 3) {
        await screen.findByText(/Account authorization changed/);
        expect(stripe.handleNextAction).not.toHaveBeenCalled();
      }
      expect(client.renew).toHaveBeenCalledOnce();
    }
  );

  it('refreshes the same closed checkout after its handoff joins an older status read', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const { client, stripe, setCurrent } = setup();
    const handoff = deferred<{ status: string; clientSecret: string }>();
    client.confirm.mockReturnValueOnce(handoff.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());

    const oldStatus = deferred<FirstInvoice>();
    const reads = client.read.mock.calls.length;
    client.read.mockReturnValueOnce(oldStatus.promise);
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() => expect(client.read).toHaveBeenCalledTimes(reads + 1));
    await act(async () => {
      handoff.resolve({ status: 'requires_action', clientSecret: 'fixture' });
      await handoff.promise;
    });
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    expect(client.read).toHaveBeenCalledTimes(reads + 1);

    setCurrent({ ...initial, state: 'RECONCILING' });
    await act(async () => {
      oldStatus.resolve(initial);
      await oldStatus.promise;
    });
    await screen.findByText(/Account is reconciling this payment/);
    expect(client.read).toHaveBeenCalledTimes(reads + 2);
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('holds a closed confirmation when the same Account attempt rejects stale evidence', async () => {
    const { client, stripe, setCurrent } = setup();
    let refuse!: (error: FirstInvoiceError) => void;
    client.confirm.mockReturnValue(
      new Promise((_, reject) => {
        refuse = reject;
      })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    setCurrent({
      ...initial,
      preRowOriginalRequestId: client.confirm.mock.calls[0][2].requestId,
    });
    await act(async () => {
      refuse(new FirstInvoiceError(409));
    });
    const reopen = await screen.findByRole<HTMLButtonElement>('button', {
      name: 'Resume checkout',
    });
    await waitFor(() => expect(reopen.disabled).toBe(false));
    fireEvent.click(reopen);
    await screen.findByRole('button', { name: 'Renew exact authorization' });
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('uses the same ready Stripe handle while the original confirmation is in flight', async () => {
    const { client, stripe, replaceStripe } = setup();
    const confirmation = deferred<{ status: string; clientSecret: string }>();
    client.confirm.mockReturnValue(confirmation.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(1));
    replaceStripe(stripe);
    await act(async () =>
      confirmation.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    await waitFor(() =>
      expect(stripe.handleNextAction).toHaveBeenCalledExactlyOnceWith({
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    expect(client.confirm).toHaveBeenCalledTimes(1);
    expect(client.reauthenticate).toHaveBeenCalledTimes(1);
    expect(client.renew).not.toHaveBeenCalled();
    expect(screen.queryByText(/Account confirmed and committed/)).toBeNull();
    expect(document.body.textContent).not.toContain(
      'pi_existing_secret_ephemeral'
    );
  });

  it('queries the same Account invoice without starting Stripe after the original deadline', async () => {
    const now = vi.spyOn(Date, 'now');
    const { client, stripe } = setup();
    const confirmation = deferred<{ status: string; clientSecret: string }>();
    client.confirm.mockReturnValue(confirmation.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    const callsBeforeReply = client.read.mock.calls.length;

    now.mockReturnValue(Date.parse(initial.expiresAt));
    await act(async () =>
      confirmation.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );

    await screen.findByText(
      /The original checkout expired before Stripe authentication/
    );
    await waitFor(() =>
      expect(client.read.mock.calls.length).toBeGreaterThan(callsBeforeReply)
    );
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(document.body.textContent).not.toContain(
      'pi_existing_secret_ephemeral'
    );
  });

  it.each(['removal', 'handle', 'context'])(
    'refuses a changed Stripe binding in flight (%s)',
    async (replacementKind) => {
      const { client, stripe, replaceStripe } = setup();
      const confirmation = deferred<{ status: string; clientSecret: string }>();
      client.confirm.mockReturnValue(confirmation.promise);
      fireEvent.click(await consent());
      await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(1));
      const replacement = {
        handleNextAction: vi.fn<HostingStripe['handleNextAction']>(),
      };
      if (replacementKind === 'removal') {
        replaceStripe(null);
        replaceStripe(stripe);
      } else if (replacementKind === 'handle') {
        replaceStripe(replacement);
        replaceStripe(stripe);
      } else {
        replaceStripe(stripe, {});
      }
      await act(async () =>
        confirmation.resolve({
          status: 'requires_action',
          clientSecret: 'pi_existing_secret_ephemeral',
        })
      );
      await screen.findByText(
        /Stripe authentication is unavailable. Check Account status/
      );
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(replacement.handleNextAction).not.toHaveBeenCalled();
      expect(client.confirm).toHaveBeenCalledTimes(1);
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it('preserves the original confirmation but refuses a replaced Stripe handle', async () => {
    const { client, stripe, replaceStripe } = setup();
    const confirmation = deferred<{ status: string; clientSecret: string }>();
    client.confirm.mockReturnValue(confirmation.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(1));
    const original = client.confirm.mock.calls[0][2].requestId;
    const replacement = {
      handleNextAction: vi.fn<HostingStripe['handleNextAction']>(),
    };
    replaceStripe(replacement);
    await act(async () =>
      confirmation.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    await screen.findByText(
      /Stripe authentication is unavailable. Check Account status/
    );
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
    expect(replacement.handleNextAction).not.toHaveBeenCalled();
    expect(client.confirm.mock.calls[0][2].requestId).toBe(original);
    expect(client.confirm).toHaveBeenCalledTimes(1);
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('requires exact invoice/instrument/amount consent and primary reauth, locking duplicate clicks', async () => {
    const { client, stripe } = setup();
    await screen.findByText('in_existing');
    expect(
      screen.queryByRole('button', { name: 'Renew exact authorization' })
    ).toBeNull();
    expect(
      (
        screen.getByRole('button', {
          name: 'Authorize first-invoice charge',
        }) as HTMLButtonElement
      ).disabled
    ).toBe(true);
    const button = await consent();
    const confirmation = deferred<{
      status: string;
      clientSecret: string | null;
    }>();
    client.confirm.mockReturnValue(confirmation.promise);
    const readsBeforeSubmit = client.read.mock.calls.length;
    act(() => {
      fireEvent.click(button);
      expect((button as HTMLButtonElement).disabled).toBe(false);
      fireEvent.click(button);
    });
    await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(1));
    expect(client.read).toHaveBeenCalledTimes(readsBeforeSubmit + 1);
    expect(client.reauthenticate).toHaveBeenCalledTimes(1);
    const reauth = client.reauthenticate.mock.calls[0][1];
    const request = client.confirm.mock.calls[0][2];
    expect(reauth).toMatchObject({
      email: 'owner@example.com',
      secret: 'primary-secret',
      confirmationRequestId: request.requestId,
      billingBinding: {
        originalRequestId: request.requestId,
        expectedRowVersion: initial.expectedRowVersion,
        expectedAuthorizationVersion: 0,
        acceptedTupleDigest: initial.tupleDigest,
        invoiceExpiresAt: initial.expiresAt,
        authorizationPurpose: 'INITIAL_CONFIRMATION',
      },
    });
    expect(reauth.requestId).not.toBe(request.requestId);
    expect(request).toMatchObject({
      expectedRowVersion: 3,
      acceptedTupleDigest: initial.tupleDigest,
      acceptCharge: true,
    });
    expect(
      (
        screen.getByLabelText(
          'Primary authentication secret'
        ) as HTMLInputElement
      ).value
    ).toBe('');
    await act(async () =>
      confirmation.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    await waitFor(() =>
      expect(stripe.handleNextAction).toHaveBeenCalledExactlyOnceWith({
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    expect(screen.queryByText(/Account confirmed and committed/)).toBeNull();
    expect(document.body.textContent).not.toContain(
      'pi_existing_secret_ephemeral'
    );
  });

  it('keeps ended Account sessions from opening a new payment prompt', async () => {
    const { client, stripe } = setup(initial, true, () => false);
    fireEvent.click(await consent());
    await screen.findByText(
      /This Account sign-in ended before payment authentication could start/
    );
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('lets the owner correct a refused primary secret with a fresh reauth request ID', async () => {
    const { client } = setup();
    client.reauthenticate.mockRejectedValueOnce(
      new FirstInvoiceError(401, 'AUTH_INVALID_CREDENTIALS')
    );
    const button = await consent();
    fireEvent.click(button);

    await screen.findByText(
      'Account refused the primary authentication secret. Check the email and secret, then review and authorize this exact charge again.'
    );
    expect(client.confirm).not.toHaveBeenCalled();
    const refusedRequestId = client.reauthenticate.mock.calls[0][1].requestId;

    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'corrected-secret' },
    });
    expect(
      screen.queryByText(/Account refused the primary authentication secret/)
    ).toBeNull();
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(button);

    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    expect(client.reauthenticate.mock.calls[1][1].requestId).not.toBe(
      refusedRequestId
    );
  });

  it('keeps the same reauth request ID after an unknown response', async () => {
    const { client } = setup();
    client.reauthenticate
      .mockRejectedValueOnce(new FirstInvoiceError(0))
      .mockResolvedValueOnce({
        evidenceId: '55555555-5555-4555-8555-555555555555',
      });
    const button = await consent();
    fireEvent.click(button);

    await screen.findByText(
      /To retry, re-enter the same secret or code.*check Account status and explicitly renew the original operation/
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(
      (
        screen.getByLabelText(
          'Primary authentication secret'
        ) as HTMLInputElement
      ).value
    ).toBe('');
    const uncertainRequestId = client.reauthenticate.mock.calls[0][1].requestId;

    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(button);

    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    expect(client.reauthenticate.mock.calls[1][1].requestId).toBe(
      uncertainRequestId
    );
  });

  it.each(['processing', 'succeeded'])(
    'keeps provider %s pending until independent Account COMMITTED read',
    async (status) => {
      const { client, stripe, setCurrent } = setup();
      client.confirm.mockResolvedValue({ status, clientSecret: null });
      fireEvent.click(await consent());
      await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
      await screen.findByText(
        'Waiting for Account to verify and commit payment completion.'
      );
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(screen.queryByText(/Account confirmed and committed/)).toBeNull();
      setCurrent({ ...initial, state: 'COMMITTED', expectedRowVersion: 4 });
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      await screen.findByText(
        'Account confirmed and committed this first-invoice payment.'
      );
      expect(screen.queryByRole('checkbox')).toBeNull();
    }
  );

  it('refuses a stale tuple before primary authentication or provider dispatch', async () => {
    const { client, setCurrent } = setup();
    const button = await consent();
    setCurrent({ ...initial, amount: '1500', expectedRowVersion: 4 });
    fireEvent.click(button);
    await screen.findByText(
      'The invoice changed or expired. Review the current details again.'
    );
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect((screen.getByRole('checkbox') as HTMLInputElement).checked).toBe(
      false
    );
    expect(screen.getByText('USD 15.00 (1500 minor units)')).toBeTruthy();
  });

  it.each(['transport exception', 'unqualified HTTP 408'])(
    'retries an ambiguous confirmation with exactly the same IDs, tuple, and evidence (%s)',
    async (errorKind) => {
      const { client, setCurrent } = setup();
      client.confirm
        .mockRejectedValueOnce(
          errorKind === 'transport exception'
            ? new Error('private provider response')
            : new FirstInvoiceError(408)
        )
        .mockResolvedValueOnce({ status: 'processing', clientSecret: null });
      fireEvent.click(await consent());
      await screen.findByText(
        'The result is unknown. Check Account status or retry this same confirmation. Do not start another payment.'
      );
      setCurrent({
        ...initial,
        confirmationRequestId: client.confirm.mock.calls[0][2].requestId,
        authorizationVersion: 1,
      });
      fireEvent.click(
        screen.getByRole('button', { name: 'Resume exact confirmation' })
      );
      await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(2));
      expect(client.confirm.mock.calls[1]).toEqual(
        client.confirm.mock.calls[0]
      );
      expect(client.reauthenticate).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(document.body.textContent).not.toContain(
        'private provider response'
      );
    }
  );

  it.each([409, 410])(
    'explicitly renews the same original operation after status %i and no confirmation row',
    async (status) => {
      const { client, stripe, setCurrent } = setup();
      client.confirm
        .mockRejectedValueOnce(new Error('private uncertain response'))
        .mockRejectedValueOnce(new FirstInvoiceError(status));
      fireEvent.click(await consent());
      await screen.findByText(
        'The result is unknown. Check Account status or retry this same confirmation. Do not start another payment.'
      );
      const original = client.confirm.mock.calls[0][2];
      setCurrent({ ...initial, preRowOriginalRequestId: original.requestId });
      fireEvent.click(
        screen.getByRole('button', { name: 'Resume exact confirmation' })
      );
      await screen.findByText(
        'Your earlier confirmation is unresolved. You can explicitly renew authorization for this same invoice and original payment operation.'
      );
      expect(client.confirm.mock.calls[1]).toEqual(
        client.confirm.mock.calls[0]
      );
      expect(screen.queryByRole('checkbox')).toBeNull();
      expect(
        screen.queryByLabelText('Primary authentication secret')
      ).toBeNull();
      expect(
        screen.getByRole('button', { name: 'Renew exact authorization' })
      ).toBeTruthy();

      for (let count = 0; count < 2; count += 1) {
        const reads = client.read.mock.calls.length;
        fireEvent.click(
          screen.getByRole('button', { name: 'Check Account status' })
        );
        await waitFor(() =>
          expect(client.read.mock.calls.length).toBeGreaterThan(reads)
        );
        await waitFor(() =>
          expect(
            (
              screen.getByRole('button', {
                name: 'Check Account status',
              }) as HTMLButtonElement
            ).disabled
          ).toBe(false)
        );
      }
      expect(client.confirm).toHaveBeenCalledTimes(2);
      expect(client.reauthenticate).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(document.body.textContent).not.toContain(
        'private uncertain response'
      );

      // A different invoice tuple cannot borrow the original operation's authority.
      setCurrent({
        ...initial,
        paymentIntentId: 'pi_changed',
        preRowOriginalRequestId: original.requestId,
      });
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      await screen.findByText('pi_changed');
      expect(
        screen.queryByRole('button', { name: 'Renew exact authorization' })
      ).toBeNull();
      setCurrent({ ...initial, preRowOriginalRequestId: original.requestId });
      fireEvent.click(
        screen.getByRole('button', { name: 'Check Account status' })
      );
      const renewal = await screen.findByRole('button', {
        name: 'Renew exact authorization',
      });
      expect(client.reauthenticate).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      client.reauthenticate.mockResolvedValueOnce({
        evidenceId: '55555555-5555-4555-8555-555555555555',
      });
      client.renew.mockResolvedValue({
        status: 'processing',
        clientSecret: null,
      });
      fireEvent.click(renewal);
      fireEvent.change(screen.getByLabelText('Account email'), {
        target: { value: 'owner@example.com' },
      });
      fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
        target: { value: 'fresh-secret' },
      });
      fireEvent.click(screen.getByRole('checkbox'));
      fireEvent.click(
        screen.getByRole('button', { name: 'Resume exact confirmation' })
      );
      await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
      expect(client.renew.mock.calls[0][2]).toMatchObject({
        requestId: original.requestId,
        acceptedTupleDigest: original.acceptedTupleDigest,
        expectedRowVersion: original.expectedRowVersion,
        expectedAuthorizationVersion: 0,
        reauthenticationEvidenceId: '55555555-5555-4555-8555-555555555555',
        acceptCharge: true,
      });
      const renewRequest = client.renew.mock.calls[0][2];
      const renewalProof = client.reauthenticate.mock.calls[1][1];
      expect(renewRequest.authorizationRequestId).not.toBe(original.requestId);
      expect(renewalProof.confirmationRequestId).toBe(
        renewRequest.authorizationRequestId
      );
      expect(renewalProof.requestId).not.toBe(
        client.reauthenticate.mock.calls[0][1].requestId
      );
      expect(renewalProof.billingBinding).toEqual({
        originalRequestId: original.requestId,
        expectedRowVersion: original.expectedRowVersion,
        expectedAuthorizationVersion: 0,
        acceptedTupleDigest: original.acceptedTupleDigest,
        invoiceExpiresAt: initial.expiresAt,
        authorizationPurpose: 'PRE_ROW_RENEWAL',
      });
      expect(client.confirm).toHaveBeenCalledTimes(2);
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
    }
  );

  it('does not dispatch after local close interrupts primary reauthentication', async () => {
    const { client } = setup();
    const proof = deferred<{ evidenceId: string }>();
    client.reauthenticate.mockReturnValue(proof.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    await act(async () =>
      proof.resolve({ evidenceId: '33333333-3333-4333-8333-333333333333' })
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(screen.getByText(/Checkout closed/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Resume checkout' }));
    await screen.findByText('in_existing');
    expect((screen.getByRole('checkbox') as HTMLInputElement).checked).toBe(
      false
    );
    expect(
      (
        screen.getByLabelText(
          'Primary authentication secret'
        ) as HTMLInputElement
      ).disabled
    ).toBe(true);
    expect(client.reauthenticate).toHaveBeenCalledOnce();
  });

  it('reports a first opening-proof conflict after local close without dispatching', async () => {
    const { client, stripe } = setup();
    let refuse!: (error: FirstInvoiceError) => void;
    client.reauthenticate.mockReturnValueOnce(
      new Promise((_, reject) => {
        refuse = reject;
      })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    const priorReads = client.read.mock.calls.length;
    await act(async () => refuse(new FirstInvoiceError(409)));
    expect(client.read).toHaveBeenCalledTimes(priorReads + 1);
    const reopen = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Resume checkout',
    });
    await waitFor(() => expect(reopen.disabled).toBe(false));
    fireEvent.click(reopen);
    await screen.findByText(
      /Account refused stale or expired checkout evidence/
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('reports a fresh credential refusal even if checkout closes during verification', async () => {
    const { client } = setup();
    let refuse!: (error: FirstInvoiceError) => void;
    client.reauthenticate.mockReturnValueOnce(
      new Promise((_, reject) => {
        refuse = reject;
      })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    await act(async () =>
      refuse(new FirstInvoiceError(401, 'AUTH_INVALID_CREDENTIALS'))
    );
    const reopen = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Resume checkout',
    });
    await waitFor(() => expect(reopen.disabled).toBe(false));
    fireEvent.click(reopen);
    await screen.findByText(
      /Account refused the primary authentication secret/
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledTimes(2));
    const [first, second] = client.reauthenticate.mock.calls.map(
      (call) => call[1]
    );
    expect(second.requestId).not.toBe(first.requestId);
    expect(second.confirmationRequestId).toBe(first.confirmationRequestId);
  });

  it('continues read-only status polling for a locally closed reconciliation', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const { client, stripe, setCurrent } = setup({
      ...initial,
      state: 'RECONCILING',
    });
    await screen.findByText(/Account is reconciling this payment/);
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    const priorReads = client.read.mock.calls.length;
    setCurrent({ ...initial, state: 'COMMITTED' });
    await act(async () => vi.advanceTimersByTimeAsync(3000));
    await screen.findByText(/Account confirmed and committed/);
    expect(client.read).toHaveBeenCalledTimes(priorReads + 1);
    await act(async () => vi.advanceTimersByTimeAsync(6000));
    expect(client.read).toHaveBeenCalledTimes(priorReads + 1);
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it.each([
    'processing',
    'succeeded',
    'lost transport reply',
    'ambiguous Gateway response',
    'unqualified HTTP 408',
  ])(
    'refreshes closed Account status after %s settles at expiry',
    async (status) => {
      const { client, stripe, setCurrent } = setup();
      const now = vi.spyOn(Date, 'now');
      const handoff = deferred<{ status: string; clientSecret: null }>();
      client.confirm.mockReturnValueOnce(
        status === 'lost transport reply' ||
          status === 'ambiguous Gateway response' ||
          status === 'unqualified HTTP 408'
          ? handoff.promise.then(() => {
              const errorStatus =
                status === 'lost transport reply'
                  ? 0
                  : status === 'unqualified HTTP 408'
                    ? 408
                    : 502;
              throw new FirstInvoiceError(errorStatus);
            })
          : handoff.promise
      );
      fireEvent.click(await consent());
      await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
      fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
      now.mockReturnValue(Date.parse(initial.expiresAt));
      setCurrent({ ...initial, state: 'COMMITTED' });
      const before = client.read.mock.calls.length;
      await act(async () => {
        handoff.resolve({ status, clientSecret: null });
        await handoff.promise;
      });
      await screen.findByText(
        /Account confirmed and committed this first-invoice payment/
      );
      expect(client.read).toHaveBeenCalledTimes(before + 1);
      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
    }
  );

  it.each([false, true])(
    'distinguishes rate-limit refusal from unresolved prior proof (%s)',
    async (priorUnresolved) => {
      const { client } = setup();
      if (priorUnresolved) {
        client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(0));
        fireEvent.click(await consent());
        await screen.findByText(/Account may have saved/);
        fireEvent.change(
          screen.getByLabelText('Primary authentication secret'),
          {
            target: { value: 'primary-secret' },
          }
        );
      }

      client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(429));
      fireEvent.click(
        priorUnresolved
          ? screen.getByRole('button', {
              name: /Authorize first-invoice charge|Resume exact confirmation/,
            })
          : await consent()
      );
      await screen.findByText(
        priorUnresolved
          ? /Too many authentication requests.*earlier attempt is still unresolved/
          : /Too many authentication requests.*This request did not reach Account/
      );
      expect(screen.queryByText(/Account may have saved/)).toBeNull();
      if (priorUnresolved) {
        expect(client.reauthenticate.mock.calls[1][1]).toEqual(
          client.reauthenticate.mock.calls[0][1]
        );
      }
      expect(client.confirm).not.toHaveBeenCalled();
      expect(client.renew).not.toHaveBeenCalled();
    }
  );

  it.each([false, true])(
    'preserves payment identity across a pre-Account refusal (earlier uncertain: %s)',
    async (priorUnresolved) => {
      const { client } = setup();
      if (priorUnresolved) {
        client.confirm.mockRejectedValueOnce(new FirstInvoiceError(0));
        fireEvent.click(await consent());
        await screen.findByText(/The result is unknown/);
      }
      client.confirm.mockRejectedValueOnce(new FirstInvoiceError(429));
      fireEvent.click(
        priorUnresolved
          ? screen.getByRole('button', { name: /Resume exact confirmation/ })
          : await consent()
      );
      await screen.findByText(
        priorUnresolved
          ? /Too many payment requests.*earlier confirmation is still unresolved/
          : /Too many payment requests.*This request did not reach Account/
      );
      if (priorUnresolved) {
        expect(client.confirm.mock.calls[1]).toEqual(
          client.confirm.mock.calls[0]
        );
      } else {
        expect(screen.queryByText(/The result is unknown/)).toBeNull();
      }
    }
  );

  it.each([false, true])(
    'shows a payment rate-limit refusal while closed (earlier uncertain: %s)',
    async (priorUnresolved) => {
      vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
      const { client } = setup();
      if (priorUnresolved) {
        client.confirm.mockRejectedValueOnce(new FirstInvoiceError(0));
        fireEvent.click(await consent());
        await screen.findByText(/The result is unknown/);
      }
      let refuse!: (error: FirstInvoiceError) => void;
      client.confirm.mockReturnValueOnce(
        new Promise((_, reject) => {
          refuse = reject;
        })
      );
      fireEvent.click(
        priorUnresolved
          ? screen.getByRole('button', { name: /Resume exact confirmation/ })
          : await consent()
      );
      const expectedCalls = priorUnresolved ? 2 : 1;
      await waitFor(() =>
        expect(client.confirm).toHaveBeenCalledTimes(expectedCalls)
      );
      fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
      await act(async () => refuse(new FirstInvoiceError(429)));
      await screen.findByText(
        priorUnresolved
          ? /Too many payment requests.*earlier confirmation is still unresolved/
          : /Too many payment requests.*This request did not reach Account/
      );
      expect(client.confirm).toHaveBeenCalledTimes(expectedCalls);
      expect(client.renew).not.toHaveBeenCalled();
      const readsBeforeInterval = client.read.mock.calls.length;
      await act(async () => vi.advanceTimersByTimeAsync(3_000));
      expect(client.read).toHaveBeenCalledTimes(
        readsBeforeInterval + (priorUnresolved ? 1 : 0)
      );
    }
  );

  it('observes Account once after an ambiguous open-checkout reply at invoice expiry', async () => {
    const now = vi.spyOn(Date, 'now');
    const { client, setCurrent, stripe } = setup();
    let loseReply!: (error: FirstInvoiceError) => void;
    client.confirm.mockReturnValueOnce(
      new Promise((_, reject) => {
        loseReply = reject;
      })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    const priorReads = client.read.mock.calls.length;
    now.mockReturnValue(Date.parse(initial.expiresAt));
    setCurrent({ ...initial, state: 'COMMITTED' });
    await act(async () => loseReply(new FirstInvoiceError(0)));
    await screen.findByText(
      /Account confirmed and committed this first-invoice payment/
    );
    expect(client.read).toHaveBeenCalledTimes(priorReads + 1);
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('close after dispatch does not imply cancellation, and resumes the same operation', async () => {
    const { client, stripe } = setup();
    const reply = deferred<{ status: string; clientSecret: string | null }>();
    client.confirm
      .mockReturnValueOnce(reply.promise)
      .mockResolvedValueOnce({ status: 'processing', clientSecret: null });
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
    const priorReads = client.read.mock.calls.length;
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() =>
      expect(client.read.mock.calls.length).toBeGreaterThan(priorReads)
    );
    expect(
      (
        screen.getByRole('button', {
          name: 'Resume checkout',
        }) as HTMLButtonElement
      ).disabled
    ).toBe(true);
    expect(client.confirm).toHaveBeenCalledOnce();
    const readsBeforeReply = client.read.mock.calls.length;
    await act(async () =>
      reply.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      })
    );
    expect(client.read).toHaveBeenCalledTimes(readsBeforeReply + 1);
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'Resume checkout' }));
    await screen.findByText('in_existing');
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(
      screen.getByRole('button', { name: 'Resume exact confirmation' })
    );
    await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(2));
    expect(client.confirm.mock.calls[1]).toEqual(client.confirm.mock.calls[0]);
  });

  it.each([false, true])(
    'refreshes Account without exposing returned or thrown Stripe failure (throws %s)',
    async (throws) => {
      const { client, stripe } = setup();
      if (throws) {
        stripe.handleNextAction.mockRejectedValue(
          new Error('private client secret')
        );
      } else {
        stripe.handleNextAction.mockResolvedValue({
          error: { type: 'api_error', message: 'private client secret' },
        });
      }
      fireEvent.click(await consent());
      await screen.findByText(
        'Stripe authentication was not completed. Check Account status or resume the same confirmation.'
      );
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(3));
      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(screen.queryByText(/Account confirmed and committed/)).toBeNull();
      expect(document.body.textContent).not.toContain('private client secret');
    }
  );

  it('keeps reload of a retained confirmation read-only without a fresh payment or proof', async () => {
    const retainedId = '44444444-4444-4444-8444-444444444444';
    const { client, stripe } = setup({
      ...initial,
      confirmationRequestId: retainedId,
    });
    await screen.findByText('in_existing');
    expect(
      screen.getByText(/Account retained an earlier confirmation/)
    ).toBeTruthy();
    expect(screen.queryByLabelText('Primary authentication secret')).toBeNull();
    expect(screen.queryByRole('checkbox')).toBeNull();
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await waitFor(() =>
      expect(client.read.mock.calls.length).toBeGreaterThan(1)
    );
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it.each(['same operation', 'different operation', 'changed charge'] as const)(
    'keeps a dispatched attempt status-only after a row-version change for the %s',
    async (operation) => {
      const { client, setCurrent } = setup();
      client.confirm.mockResolvedValue({
        status: 'processing',
        clientSecret: null,
      });
      fireEvent.click(await consent());
      await screen.findByText(
        'Waiting for Account to verify and commit payment completion.'
      );
      const originalRequestId = client.confirm.mock.calls[0][2].requestId;
      setCurrent({
        ...initial,
        expectedRowVersion: 4,
        confirmationRequestId:
          operation !== 'different operation'
            ? originalRequestId
            : '55555555-5555-4555-8555-555555555555',
        ...(operation === 'changed charge' ? { amount: '1599' } : {}),
        authorizationVersion: 1,
      });

      fireEvent.click(
        screen.getByRole('button', { name: 'Resume exact confirmation' })
      );
      await screen.findByText(
        /The invoice changed or expired after confirmation was sent/
      );

      expect(client.confirm).toHaveBeenCalledOnce();
      expect(client.renew).not.toHaveBeenCalled();
      expect(screen.queryByRole('checkbox')).toBeNull();
      expect(
        screen.queryByRole('button', { name: 'Renew exact authorization' })
      ).toBeNull();
      expect(
        screen.getByText(/Only status recovery is available/)
      ).toBeTruthy();
    }
  );

  it('holds an authorized-but-unconfirmed result until explicit same-operation renewal', async () => {
    const { client, stripe, setCurrent } = setup();
    client.confirm.mockResolvedValue({
      status: 'AUTHORIZED_NOT_CONFIRMED',
      clientSecret: null,
    });
    fireEvent.click(await consent());
    await screen.findByText(
      /Account retained the authorization, but provider confirmation is unresolved/
    );
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Resume exact confirmation' })
    ).toBeNull();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
    expect(client.confirm).toHaveBeenCalledOnce();
    const originalRequestId = client.confirm.mock.calls[0][2].requestId;
    setCurrent({
      ...initial,
      confirmationRequestId: originalRequestId,
      authorizationVersion: 1,
    });
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    const renew = await screen.findByRole('button', {
      name: 'Renew exact authorization',
    });
    expect(client.renew).not.toHaveBeenCalled();
    expect(screen.queryByRole('checkbox')).toBeNull();
    fireEvent.click(renew);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
    expect(client.confirm).toHaveBeenCalledOnce();
    expect(client.reauthenticate).toHaveBeenCalledTimes(2);
    expect(client.reauthenticate.mock.calls[1][1].billingBinding).toMatchObject(
      {
        originalRequestId,
        expectedAuthorizationVersion: 1,
        authorizationPurpose: 'FOLLOWUP_RENEWAL',
      }
    );
    expect(client.renew.mock.calls[0][2]).toMatchObject({
      requestId: originalRequestId,
      expectedAuthorizationVersion: 1,
      acceptCharge: true,
    });
  });

  it.each([false, true])(
    'moves renewal focus only when a failed status read removes the focused form (outside: %s)',
    async (outside) => {
      const { client } = setup({
        ...initial,
        confirmationRequestId: '44444444-4444-4444-8444-444444444444',
        authorizationVersion: 1,
      });
      fireEvent.click(
        await screen.findByRole('button', { name: 'Renew exact authorization' })
      );
      const email = screen.getByLabelText('Account email');
      expect(document.activeElement).toBe(email);
      const status = screen.getByRole('button', {
        name: 'Check Account status',
      });
      if (outside) status.focus();
      client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
      fireEvent.click(status);
      await screen.findByText(/The owner invoice is unavailable/);
      expect(screen.queryByLabelText('Account email')).toBeNull();
      expect(document.activeElement).toBe(
        outside
          ? status
          : screen.getByRole('heading', { name: 'Hosting first invoice' })
      );
    }
  );

  it('keeps the original opening proof identity when Account retained no operation', async () => {
    const { client } = setup();
    client.reauthenticate
      .mockRejectedValueOnce(new FirstInvoiceError(0))
      .mockRejectedValueOnce(new FirstInvoiceError(409));
    fireEvent.click(await consent());
    await screen.findByText(
      /Account may have saved your primary authentication/
    );
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'primary-secret' },
    });
    fireEvent.click(
      screen.getByRole('button', { name: 'Authorize first-invoice charge' })
    );
    await screen.findByText(
      /Account did not retain this opening authentication/
    );
    expect(client.reauthenticate).toHaveBeenCalledTimes(2);
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    expect(client.reauthenticate.mock.calls[2][1]).toEqual(
      client.reauthenticate.mock.calls[0][1]
    );
  });

  it('does not present an old cancellation as current after an open status refresh fails', async () => {
    const { client } = setup({ ...initial, state: 'CANCELED' });
    await screen.findByText(/Account recorded this checkout as canceled/);
    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText(/The owner invoice is unavailable/);
    expect(
      screen.queryByText(/Account recorded this checkout as canceled/)
    ).toBeNull();
    expect(
      screen.getByRole('button', { name: 'Check Account status' })
    ).toHaveProperty('disabled', false);
  });

  it('cannot turn a vanished retained operation into new initial consent', async () => {
    const { client, setCurrent } = setup({
      ...initial,
      confirmationRequestId: '44444444-4444-4444-8444-444444444444',
      authorizationVersion: 1,
    });
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    const authorize = await consent();
    setCurrent(initial);
    fireEvent.click(authorize);
    await screen.findByText(
      'Account no longer exposes the original operation. Check its status before renewing authorization.'
    );
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('requires another explicit renewal if the authorization version moves before proof', async () => {
    const retained = {
      ...initial,
      confirmationRequestId: '44444444-4444-4444-8444-444444444444',
      authorizationVersion: 2,
    };
    const { client, setCurrent } = setup(retained);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    const authorize = await consent();
    setCurrent({ ...retained, authorizationVersion: 3 });
    fireEvent.click(authorize);
    await screen.findByText(
      /Check its status and explicitly renew the current authorization/
    );
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('does not send a renewal after a newer authorization becomes visible during authentication', async () => {
    const requestId = '44444444-4444-4444-8444-444444444444';
    const retained = {
      ...initial,
      confirmationRequestId: requestId,
      authorizationVersion: 2,
    };
    const { client, setCurrent } = setup(retained);
    const proof = deferred<{ evidenceId: string }>();
    client.reauthenticate.mockReturnValueOnce(proof.promise);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    fireEvent.click(await consent());
    await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
    const readCount = client.read.mock.calls.length;
    const nextStatus = deferred<FirstInvoice>();
    client.read.mockReturnValueOnce(nextStatus.promise);
    const check = screen.getByRole<HTMLButtonElement>('button', {
      name: 'Check Account status',
    });
    fireEvent.click(check);
    await waitFor(() =>
      expect(client.read).toHaveBeenCalledTimes(readCount + 1)
    );
    await act(async () => {
      proof.resolve({ evidenceId: '33333333-3333-4333-8333-333333333333' });
      await proof.promise;
    });
    expect(client.renew).not.toHaveBeenCalled();
    setCurrent({ ...retained, authorizationVersion: 3 });
    await act(async () => {
      nextStatus.resolve({ ...retained, authorizationVersion: 3 });
      await nextStatus.promise;
    });
    await screen.findByText(
      /Account status changed while authentication was in progress/
    );
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    const authorize = await consent();
    fireEvent.click(authorize);
    await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
    expect(client.renew.mock.calls[0][2]).toMatchObject({
      requestId,
      expectedAuthorizationVersion: 3,
      acceptCharge: true,
    });
  });

  it('does not queue an offline preflight or send payment automatically on reconnect', async () => {
    const { client } = setup();
    const authorize = await consent();
    act(() => onlineManager.setOnline(false));
    try {
      client.read.mockRejectedValueOnce(new TypeError('fixture offline'));
      fireEvent.click(authorize);
      await screen.findByText(
        /Check Account status before authorizing. No new confirmation was sent/
      );
      expect(client.read).toHaveBeenCalledTimes(2);
      expect(client.reauthenticate).not.toHaveBeenCalled();
      expect(client.confirm).not.toHaveBeenCalled();
    } finally {
      await act(async () => {
        onlineManager.setOnline(true);
      });
    }
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
  });

  it('explains a discarded Stripe handoff after the Account status read fails', async () => {
    const { client, stripe } = setup();
    const handoff = deferred<{ status: string; clientSecret: string }>();
    client.confirm.mockReturnValueOnce(handoff.promise);
    fireEvent.click(await consent());
    await waitFor(() => expect(client.confirm).toHaveBeenCalledOnce());
    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText(/The owner invoice is unavailable/);
    await act(async () => {
      handoff.resolve({
        status: 'requires_action',
        clientSecret: 'pi_existing_secret_ephemeral',
      });
      await handoff.promise;
    });
    await screen.findByText(
      /Stripe authentication did not start because the Account status check failed/
    );
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText('in_existing');
    await screen.findByText(/resume only this same operation/);
    expect(client.confirm).toHaveBeenCalledOnce();
    const original = client.confirm.mock.calls[0][2];
    client.confirm.mockResolvedValueOnce({
      status: 'processing',
      clientSecret: null,
    });
    fireEvent.click(
      screen.getByRole('button', { name: 'Resume exact confirmation' })
    );
    await waitFor(() => expect(client.confirm).toHaveBeenCalledTimes(2));
    expect(client.confirm.mock.calls[1][2]).toEqual(original);
    expect(client.reauthenticate).toHaveBeenCalledOnce();
    expect(client.renew).not.toHaveBeenCalled();
    expect(stripe.handleNextAction).not.toHaveBeenCalled();
  });

  it('clears only the preflight outage after a successful Account status read', async () => {
    const { client } = setup();
    const authorize = await consent();
    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    fireEvent.click(authorize);
    await screen.findByText(
      /Check Account status before authorizing. No new confirmation was sent/
    );
    const status = screen.getByRole('button', { name: 'Check Account status' });
    fireEvent.click(status);
    await screen.findByText('in_existing');
    expect(
      screen.queryByText(/The latest Account status check failed/)
    ).toBeNull();

    client.read.mockRejectedValueOnce(new FirstInvoiceError(503));
    fireEvent.click(status);
    await screen.findByText(/The owner invoice is unavailable/);
    expect(
      screen.queryByText(/The latest Account status check failed/)
    ).toBeNull();
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('refuses a changed original reference during the fresh consent readback', async () => {
    const original = '44444444-4444-4444-8444-444444444444';
    const { client, setCurrent } = setup({
      ...initial,
      preRowOriginalRequestId: original,
    });
    fireEvent.click(
      await screen.findByRole('button', { name: 'Renew exact authorization' })
    );
    const authorize = await consent();
    setCurrent({
      ...initial,
      preRowOriginalRequestId: '55555555-5555-4555-8555-555555555555',
    });
    fireEvent.click(authorize);
    await screen.findByText(
      'Account retained a different original operation. Review its status before explicitly renewing authorization.'
    );
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
    expect(client.renew).not.toHaveBeenCalled();
  });

  it('requires an explicit renewal click, fresh proof and consent while preserving the original payment identity', async () => {
    const original = '44444444-4444-4444-8444-444444444444';
    const { client, stripe } = setup({
      ...initial,
      confirmationRequestId: original,
      authorizationVersion: 2,
    });
    await screen.findByText('in_existing');
    expect(client.renew).not.toHaveBeenCalled();
    fireEvent.click(
      screen.getByRole('button', { name: 'Renew exact authorization' })
    );
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'fresh-secret' },
    });
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(
      screen.getByRole('button', { name: 'Resume exact confirmation' })
    );
    await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
    const renewed = client.renew.mock.calls[0][2];
    expect(renewed).toMatchObject({
      requestId: original,
      expectedAuthorizationVersion: 2,
      acceptedTupleDigest: initial.tupleDigest,
      expectedRowVersion: initial.expectedRowVersion,
      acceptCharge: true,
    });
    expect(renewed.authorizationRequestId).not.toBe(original);
    expect(client.reauthenticate.mock.calls[0][1]).toMatchObject({
      confirmationRequestId: renewed.authorizationRequestId,
      billingBinding: {
        originalRequestId: original,
        expectedRowVersion: initial.expectedRowVersion,
        expectedAuthorizationVersion: 2,
        acceptedTupleDigest: initial.tupleDigest,
        invoiceExpiresAt: initial.expiresAt,
        authorizationPurpose: 'FOLLOWUP_RENEWAL',
      },
      secret: 'fresh-secret',
    });
    expect(client.confirm).not.toHaveBeenCalled();
    await waitFor(() => expect(stripe.handleNextAction).toHaveBeenCalledOnce());
  });

  it.each(['pre-row', 'post-row'])(
    'does not offer %s authorization renewal after the original invoice expires',
    async (phase) => {
      setup({
        ...initial,
        confirmationRequestId:
          phase === 'post-row' ? '44444444-4444-4444-8444-444444444444' : null,
        preRowOriginalRequestId:
          phase === 'pre-row' ? '44444444-4444-4444-8444-444444444444' : null,
        authorizationVersion: phase === 'post-row' ? 1 : 0,
        expiresAt: '2000-01-01T00:00:00Z',
      });
      await screen.findByText('in_existing');
      expect(
        screen.queryByRole('button', { name: 'Renew exact authorization' })
      ).toBeNull();
    }
  );
  it('recovers the server-retained original after reload with explicit pre-row renewal', async () => {
    const original = '44444444-4444-4444-8444-444444444444';
    const { client } = setup({
      ...initial,
      preRowOriginalRequestId: original,
    });
    const renew = await screen.findByRole('button', {
      name: 'Renew exact authorization',
    });
    expect(client.reauthenticate).not.toHaveBeenCalled();
    fireEvent.click(renew);
    fireEvent.change(screen.getByLabelText('Account email'), {
      target: { value: 'owner@example.com' },
    });
    fireEvent.change(screen.getByLabelText('Primary authentication secret'), {
      target: { value: 'fresh-secret' },
    });
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(
      screen.getByRole('button', { name: 'Resume exact confirmation' })
    );
    await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
    const request = client.renew.mock.calls[0][2];
    expect(request).toMatchObject({
      requestId: original,
      expectedAuthorizationVersion: 0,
    });
    expect(request.authorizationRequestId).not.toBe(original);
    expect(client.reauthenticate.mock.calls[0][1].billingBinding).toMatchObject(
      {
        originalRequestId: original,
        authorizationPurpose: 'PRE_ROW_RENEWAL',
      }
    );
    expect(client.confirm).not.toHaveBeenCalled();
  });

  it.each([false, true])(
    'recovers a lost follow-up proof, with fresh evidence if requested: %s',
    async (fresh) => {
      const original = '44444444-4444-4444-8444-444444444444';
      const { client, stripe } = setup({
        ...initial,
        confirmationRequestId: original,
        authorizationVersion: 2,
      });
      const renewButton = () =>
        screen.findByRole('button', { name: 'Renew exact authorization' });
      client.reauthenticate.mockRejectedValueOnce(new FirstInvoiceError(503));
      client.renew.mockResolvedValue({
        status: 'processing',
        clientSecret: null,
      });
      fireEvent.click(await renewButton());
      fireEvent.click(await consent());
      await screen.findByText(
        /Account may have saved your primary authentication/
      );
      const first = client.reauthenticate.mock.calls[0][1];
      const status = screen.getByRole<HTMLButtonElement>('button', {
        name: 'Check Account status',
      });
      const reads = client.read.mock.calls.length;
      fireEvent.click(status);
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(reads + 1));
      await waitFor(() => expect(status.disabled).toBe(false));
      expect(client.confirm).not.toHaveBeenCalled();
      expect(client.renew).not.toHaveBeenCalled();
      const renewal = await renewButton();
      if (fresh) {
        renewal.focus();
        fireEvent.click(renewal);
        expect(document.activeElement).toBe(
          screen.getByLabelText('Account email')
        );
      }
      // Exact retry retains consent; fresh renewal explicitly requires new consent.
      if (fresh) {
        fireEvent.click(await consent());
      } else {
        fireEvent.change(
          screen.getByLabelText('Primary authentication secret'),
          { target: { value: 'primary-secret' } }
        );
        fireEvent.click(
          screen.getByRole('button', { name: 'Resume exact confirmation' })
        );
      }
      await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
      const second = client.reauthenticate.mock.calls[1][1];
      expect(second.billingBinding).toEqual(first.billingBinding);
      if (fresh) {
        expect(second.requestId).not.toBe(first.requestId);
        expect(second.confirmationRequestId).not.toBe(
          first.confirmationRequestId
        );
      } else {
        expect(second).toEqual(first);
      }
      expect(client.renew.mock.calls[0][2]).toMatchObject({
        requestId: original,
        expectedAuthorizationVersion: 2,
        authorizationRequestId: second.confirmationRequestId,
      });
      expect(client.confirm).not.toHaveBeenCalled();
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
    }
  );

  it.each([false, true])(
    'requires fresh explicit renewal when another tab wins before dispatch (closed: %s)',
    async (closed) => {
      const original = '44444444-4444-4444-8444-444444444444';
      const retained = {
        ...initial,
        confirmationRequestId: original,
        authorizationVersion: 2,
      };
      const { client, stripe, setCurrent } = setup(retained);
      const newer = deferred<void>();
      client.reauthenticate.mockImplementationOnce(async () => {
        await newer.promise;
        setCurrent({ ...retained, authorizationVersion: 3 });
        throw new FirstInvoiceError(409);
      });

      async function explicitlyRenew() {
        fireEvent.click(
          await screen.findByRole('button', {
            name: 'Renew exact authorization',
          })
        );
        fireEvent.change(screen.getByLabelText('Account email'), {
          target: { value: 'owner@example.com' },
        });
        fireEvent.change(
          screen.getByLabelText('Primary authentication secret'),
          {
            target: { value: 'fresh-secret' },
          }
        );
        fireEvent.click(screen.getByRole('checkbox'));
        fireEvent.click(
          screen.getByRole('button', { name: 'Resume exact confirmation' })
        );
      }

      await explicitlyRenew();
      await waitFor(() => expect(client.reauthenticate).toHaveBeenCalledOnce());
      if (closed)
        fireEvent.click(screen.getByRole('button', { name: 'Close checkout' }));
      await act(async () => {
        newer.resolve();
        await newer.promise;
      });
      await waitFor(() => expect(client.read).toHaveBeenCalledTimes(3));
      if (closed) {
        const resume = screen.getByRole<HTMLButtonElement>('button', {
          name: 'Resume checkout',
        });
        await waitFor(() => expect(resume.disabled).toBe(false));
        fireEvent.click(resume);
        expect(screen.queryByRole('checkbox')).toBeNull();
      }
      await screen.findByText(/Account refused this renewal/);
      expect(stripe.handleNextAction).not.toHaveBeenCalled();
      expect(client.renew).not.toHaveBeenCalled();
      expect(client.confirm).not.toHaveBeenCalled();

      await explicitlyRenew();
      await waitFor(() => expect(client.renew).toHaveBeenCalledOnce());
      expect(client.renew.mock.calls[0][2]).toMatchObject({
        requestId: original,
        expectedAuthorizationVersion: 3,
      });
      expect(
        client.reauthenticate.mock.calls[1][1].billingBinding
      ).toMatchObject({
        originalRequestId: original,
        expectedAuthorizationVersion: 3,
      });
      expect(client.reauthenticate.mock.calls[1][1].requestId).not.toBe(
        client.reauthenticate.mock.calls[0][1].requestId
      );
      expect(client.confirm).not.toHaveBeenCalled();
    }
  );

  it.each([
    ['RECONCILING', /Account is reconciling this payment/],
    [
      'OPERATOR_RECONCILIATION_REQUIRED',
      /payment requires operator reconciliation/,
    ],
  ] as const)('keeps %s read-only', async (state, message) => {
    const { client } = setup({ ...initial, state });
    await screen.findByText(message);
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Renew exact authorization' })
    ).toBeNull();
    expect(
      screen.getByRole('button', { name: 'Check Account status' })
    ).toBeTruthy();
    expect(client.reauthenticate).not.toHaveBeenCalled();
    expect(client.confirm).not.toHaveBeenCalled();
  });

  it('shows a canceled checkout without payment authorization', async () => {
    const { client } = setup({ ...initial, state: 'CANCELED' });
    await screen.findByText(/Account recorded this checkout as canceled/);
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Renew exact authorization' })
    ).toBeNull();
    expect(client.reauthenticate).not.toHaveBeenCalled();
  });

  it('keeps expired checkout read-only and owner-session refusals non-authorizing', async () => {
    const { client } = setup({ ...initial, expiresAt: '2000-01-01T00:00:00Z' });
    await screen.findByText(
      'This checkout has expired. Only Account status recovery is available.'
    );
    expect((screen.getByRole('checkbox') as HTMLInputElement).disabled).toBe(
      true
    );
    client.read.mockRejectedValue(new FirstInvoiceError(403));
    fireEvent.click(
      screen.getByRole('button', { name: 'Check Account status' })
    );
    await screen.findByText(
      'The owner invoice is unavailable. No payment completion is confirmed.'
    );
    expect(client.confirm).not.toHaveBeenCalled();
  });
});

describe('Stripe.js checkout availability', () => {
  it('bounds an unsettled script load and leaves its late result unused', async () => {
    vi.useFakeTimers();
    const late = deferred<Stripe | null>();
    vi.mocked(loadStripe).mockReturnValueOnce(late.promise);
    const loading = loadHostingStripe('pk_test_checkout');
    const failure = expect(loading).rejects.toThrow(
      'Stripe authentication took too long to load.'
    );
    await vi.advanceTimersByTimeAsync(10_000);
    await failure;
    late.resolve(null);
    await expect(loading).rejects.toThrow(
      'Stripe authentication took too long to load.'
    );
    expect(vi.getTimerCount()).toBe(0);
  });

  it('refuses a loader result already past its elapsed cutoff before the timer callback', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const elapsed = vi.spyOn(performance, 'now').mockReturnValue(0);
    const late = deferred<Stripe | null>();
    vi.mocked(loadStripe).mockReturnValueOnce(late.promise);
    const loading = loadHostingStripe('pk_test_checkout');
    elapsed.mockReturnValue(10_001);
    late.resolve({ handleNextAction: vi.fn() } as unknown as Stripe);
    await expect(loading).rejects.toThrow(
      'Stripe authentication took too long to load.'
    );
    expect(vi.getTimerCount()).toBe(0);
  });

  it('clears the deadline when the mocked loader resolves', async () => {
    vi.useFakeTimers();
    const stripe = { handleNextAction: vi.fn() } as unknown as Stripe;
    vi.mocked(loadStripe).mockResolvedValueOnce(stripe);
    const available = await loadHostingStripe('pk_test_checkout');
    expect(available.handleNextAction).toBeTypeOf('function');
    expect(vi.getTimerCount()).toBe(0);
  });
});
