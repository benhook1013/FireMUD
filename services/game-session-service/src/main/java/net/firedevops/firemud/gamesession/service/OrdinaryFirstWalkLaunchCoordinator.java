package net.firedevops.firemud.gamesession.service;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.gamesession.client.FirstWalkLaunchAuthorizationClient;
import net.firedevops.firemud.gamesession.client.FirstWalkLaunchAuthorizationClient.Authorization;
import net.firedevops.firemud.gamesession.client.StartSessionOperatorRedemptionClient;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkCurrentness;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap.Open;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs the one launch that a creator's held operator operation permits: Account authorizes it, this
 * service reserves and redeems that authorization once, the launch owner opens the realm, Account
 * settles the hold from the retained receipt, and the gameplay issuer is opened.
 *
 * <p>Repeating a call never authorizes twice. Once the launch is retained the call continues from
 * retained evidence; an attempt that was reserved but never retained stays reconciliation-only.
 */
public final class OrdinaryFirstWalkLaunchCoordinator {
  private final Steps steps;
  private final ReentrantLock running = new ReentrantLock();

  /**
   * The redeemed claims of launches that have not finished in this process, by operation. Kept so a
   * retry can still make its original template selection. Guarded by running.
   */
  private final Map<UUID, Live> live = new HashMap<>();

  /** The existing owners in the order they run; a closed seam for sequence tests. */
  interface Steps {
    OrdinaryFirstWalkLaunchRequest retained(UUID operatorOperationId);

    Authorization authorize(UUID operatorOperationId);

    GameSessionStartSessionOperatorAuthorizationCoordinator.AuthorizationResult redeem(
        Authorization authorization);

    OrdinaryFirstWalkLaunchResult launch(
        GameSessionStartSessionOperatorAttemptRepository.AttemptClaim claim,
        OrdinaryFirstWalkLaunchRequest request);

    OrdinaryFirstWalkLaunchResult continueRetained(OrdinaryFirstWalkLaunchRequest request);

    String settle(UUID operatorOperationId);

    Open openIssuer(OrdinaryFirstWalkLaunchRequest request, OrdinaryFirstWalkLaunchResult receipt);
  }

  /** The committed launch receipt and the open gameplay issuer. */
  public record Launched(OrdinaryFirstWalkLaunchResult receipt, Open issuer) {}

  OrdinaryFirstWalkLaunchCoordinator(Steps steps) {
    this.steps = Objects.requireNonNull(steps, "steps");
  }

  /**
   * Composes the coordinator from already opened clients; the caller closes them. {@code attempts}
   * must be the repository that {@code owner} uses.
   */
  public static OrdinaryFirstWalkLaunchCoordinator create(
      boolean enabled,
      String namespace,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      StartSessionOperatorRedemptionClient redemption,
      FirstWalkLaunchAuthorizationClient authorizations,
      OrdinaryDevLaunchOwner owner,
      OrdinaryFirstWalkCurrentness currentness,
      OrdinaryFirstWalkIssuerBootstrap issuer) {
    if (!enabled || !OrdinaryFirstWalkLaunchRequest.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev launch coordinator required");
    }
    Objects.requireNonNull(authorizations, "authorizations");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(currentness, "currentness");
    Objects.requireNonNull(issuer, "issuer");
    var launches = new OrdinaryFirstWalkLaunchRepository(dsl, attempts, transactions);
    var redeemer =
        new GameSessionStartSessionOperatorAuthorizationCoordinator(
            attempts, redemption, transactions, namespace);
    return new OrdinaryFirstWalkLaunchCoordinator(
        new Steps() {
          @Override
          public OrdinaryFirstWalkLaunchRequest retained(UUID operation) {
            return launches
                .read(operation)
                .map(OrdinaryFirstWalkLaunchRepository.Launch::request)
                .orElse(null);
          }

          @Override
          public Authorization authorize(UUID operation) {
            return authorizations.authorize(operation);
          }

          @Override
          public GameSessionStartSessionOperatorAuthorizationCoordinator.AuthorizationResult redeem(
              Authorization authorization) {
            return redeemer.authorizeFirstWalkLaunch(
                authorization.tuple(), authorization.transientReference());
          }

          @Override
          public OrdinaryFirstWalkLaunchResult launch(
              GameSessionStartSessionOperatorAttemptRepository.AttemptClaim claim,
              OrdinaryFirstWalkLaunchRequest request) {
            return owner.launch(claim, request);
          }

          @Override
          public OrdinaryFirstWalkLaunchResult continueRetained(
              OrdinaryFirstWalkLaunchRequest request) {
            return owner.continueRetained(request);
          }

          @Override
          public String settle(UUID operation) {
            return authorizations.settle(operation);
          }

          @Override
          public Open openIssuer(
              OrdinaryFirstWalkLaunchRequest request, OrdinaryFirstWalkLaunchResult receipt) {
            return issuer.ensureOpen(
                currentness
                    .requireLaunched(
                        request.canonicalTenantId(), receipt.realmId(), receipt.gameInstanceId())
                    .identity());
          }
        });
  }

  /** Launches, continues or reads back; call again with the same operation after any failure. */
  public Launched launch(UUID operatorOperationId) {
    Objects.requireNonNull(operatorOperationId, "operatorOperationId");
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("A launch must run outside a transaction");
    }
    if (!running.tryLock()) throw unavailable("another launch call is still running");
    try {
      return run(operatorOperationId);
    } finally {
      running.unlock();
    }
  }

  private Launched run(UUID operation) {
    var original = live.get(operation);
    var request = original != null ? original.request() : steps.retained(operation);
    OrdinaryFirstWalkLaunchResult receipt;
    if (original != null) {
      receipt = steps.launch(original.claim(), request);
    } else if (request != null) {
      receipt = steps.continueRetained(request);
    } else {
      var authorization = steps.authorize(operation);
      request = authorization.request();
      var redeemed = steps.redeem(authorization);
      if (redeemed.progress()
          != GameSessionStartSessionOperatorAuthorizationCoordinator.Progress
              .ACCOUNT_PROJECTION_ATTACHED) {
        // The original claim is gone or Account's answer is unknown; nobody may redeem again.
        throw unavailable("original attempt is " + redeemed.progress());
      }
      var claim = redeemed.claim().orElseThrow();
      live.put(operation, new Live(claim, request));
      receipt = steps.launch(claim, request);
    }
    live.remove(operation);
    if (!operation.equals(request.operatorOperationId())
        || !operation.equals(receipt.operatorOperationId())
        || !request.digest().equals(receipt.requestDigest())) {
      throw unavailable("receipt belongs to another operation");
    }
    if (!receipt.digest().equals(steps.settle(operation))) {
      throw unavailable("Account settled another receipt");
    }
    return new Launched(receipt, steps.openIssuer(request, receipt));
  }

  private record Live(
      GameSessionStartSessionOperatorAttemptRepository.AttemptClaim claim,
      OrdinaryFirstWalkLaunchRequest request) {}

  private static IllegalStateException unavailable(String reason) {
    return new IllegalStateException("Ordinary first-walk launch unavailable: " + reason);
  }
}
