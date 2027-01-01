package net.firedevops.firemud.gamedesign.publication;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicyReadGrpcCodec;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamedesign.v1.ListPublishedRealmEntryPoliciesRequest;
import net.firedevops.firemud.gamedesign.v1.ListPublishedRealmEntryPoliciesResponse;
import net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.ReadPublishedHelpTopicsRequest;
import net.firedevops.firemud.gamedesign.v1.ReadPublishedHelpTopicsResponse;
import net.firedevops.firemud.gamedesign.v1.ReadPublishedThingsRequest;
import net.firedevops.firemud.gamedesign.v1.ReadPublishedThingsResponse;
import net.firedevops.firemud.gamedesign.v1.ResolvePublishedRealmEntryPolicyRequest;
import net.firedevops.firemud.gamedesign.v1.ResolvePublishedRealmEntryPolicyResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.grpc.server.service.GrpcService;
import org.springframework.transaction.TransactionException;

/** Protected read adapter; the owner-read opt-in condition controls runtime registration. */
@GrpcService
@ConditionalOnProperty(
    prefix = "firemud.game-design.published-realm-entry-policy-read",
    name = "enabled",
    havingValue = "true")
public final class RealmPolicyPublicationGrpcService
    extends PublishedRealmEntryPolicyServiceGrpc.PublishedRealmEntryPolicyServiceImplBase {
  private final RealmPolicyPublicationService owner;
  private final String namespace;

  public RealmPolicyPublicationGrpcService(
      RealmPolicyPublicationService owner,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    this.owner = Objects.requireNonNull(owner);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Canonical workload namespace required");
    }
    this.namespace = namespace;
  }

  @Override
  public void resolvePublishedRealmEntryPolicy(
      ResolvePublishedRealmEntryPolicyRequest wire,
      StreamObserver<ResolvePublishedRealmEntryPolicyResponse> observer) {
    if (!requireGameSessionPeer(observer)) return;

    final PublishedRealmEntryPolicyReadGrpcCodec.ResolveRequest request;
    try {
      request = PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire);
    } catch (RuntimeException malformed) {
      fail(observer, Status.INVALID_ARGUMENT, "Canonical schema-1 realm policy read required");
      return;
    }
    if (!namespace.equals(request.targetNamespace())) {
      fail(observer, Status.PERMISSION_DENIED, "Realm policy target namespace differs from peer");
      return;
    }

    final PublishedRealmEntryPolicySetEvidence evidence;
    try {
      Optional<RealmPolicyPublishedEvidence.PublishedSet> stored =
          owner.readPublishedSet(request.canonicalTenantId(), request.canonicalVersionId());
      if (stored.isEmpty()) {
        fail(observer, Status.NOT_FOUND, "Published realm policy set not found");
        return;
      }
      RealmPolicyPublishedEvidence.PublishedSet ownerSet = stored.orElseThrow();
      requireExactTarget(
          request.canonicalTenantId(), request.canonicalVersionId(), ownerSet.target());
      evidence = RealmPolicyPublishedEvidenceMapper.toShared(ownerSet);
      if (!containsSelector(evidence, request.worldSlug(), request.realmSlug())) {
        fail(observer, Status.NOT_FOUND, "Published realm policy selector not found");
        return;
      }
    } catch (DataAccessException
        | org.jooq.exception.DataAccessException
        | TransactionException unavailable) {
      fail(observer, Status.UNAVAILABLE, "Published realm policy owner storage unavailable");
      return;
    } catch (IllegalArgumentException | IllegalStateException inconsistent) {
      fail(observer, Status.FAILED_PRECONDITION, "Published realm policy evidence is inconsistent");
      return;
    } catch (RuntimeException unexpected) {
      fail(observer, Status.INTERNAL, "Published realm policy owner read failed");
      return;
    }

    final ResolvePublishedRealmEntryPolicyResponse response;
    try {
      response = PublishedRealmEntryPolicyReadGrpcCodec.toResponse(request, evidence);
    } catch (IllegalArgumentException | IllegalStateException inconsistent) {
      fail(observer, Status.FAILED_PRECONDITION, "Published realm policy evidence is inconsistent");
      return;
    } catch (RuntimeException unexpected) {
      fail(observer, Status.INTERNAL, "Published realm policy response encoding failed");
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  @Override
  public void listPublishedRealmEntryPolicies(
      ListPublishedRealmEntryPoliciesRequest wire,
      StreamObserver<ListPublishedRealmEntryPoliciesResponse> observer) {
    if (!requireGameSessionPeer(observer)) return;

    final PublishedRealmEntryPolicyReadGrpcCodec.ListRequest request;
    try {
      request = PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire);
    } catch (RuntimeException malformed) {
      fail(observer, Status.INVALID_ARGUMENT, "Canonical schema-1 realm policy read required");
      return;
    }
    if (!namespace.equals(request.targetNamespace())) {
      fail(observer, Status.PERMISSION_DENIED, "Realm policy target namespace differs from peer");
      return;
    }

    final PublishedRealmEntryPolicySetEvidence evidence;
    try {
      Optional<RealmPolicyPublishedEvidence.PublishedSet> stored =
          owner.readPublishedSet(request.canonicalTenantId(), request.canonicalVersionId());
      if (stored.isEmpty()) {
        fail(observer, Status.NOT_FOUND, "Published realm policy set not found");
        return;
      }
      RealmPolicyPublishedEvidence.PublishedSet ownerSet = stored.orElseThrow();
      requireExactTarget(
          request.canonicalTenantId(), request.canonicalVersionId(), ownerSet.target());
      evidence = RealmPolicyPublishedEvidenceMapper.toShared(ownerSet);
    } catch (DataAccessException
        | org.jooq.exception.DataAccessException
        | TransactionException unavailable) {
      fail(observer, Status.UNAVAILABLE, "Published realm policy owner storage unavailable");
      return;
    } catch (IllegalArgumentException | IllegalStateException inconsistent) {
      fail(observer, Status.FAILED_PRECONDITION, "Published realm policy evidence is inconsistent");
      return;
    } catch (RuntimeException unexpected) {
      fail(observer, Status.INTERNAL, "Published realm policy owner read failed");
      return;
    }

    final ListPublishedRealmEntryPoliciesResponse response;
    try {
      response = PublishedRealmEntryPolicyReadGrpcCodec.toResponse(request, evidence);
    } catch (IllegalArgumentException | IllegalStateException inconsistent) {
      fail(observer, Status.FAILED_PRECONDITION, "Published realm policy evidence is inconsistent");
      return;
    } catch (RuntimeException unexpected) {
      fail(observer, Status.INTERNAL, "Published realm policy response encoding failed");
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  @Override
  public void readPublishedHelpTopics(
      ReadPublishedHelpTopicsRequest wire,
      StreamObserver<ReadPublishedHelpTopicsResponse> observer) {
    readPart(
        observer,
        "HELP topics",
        () -> PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire),
        PublishedRealmEntryPolicyReadGrpcCodec.HelpTopicsRequest::targetNamespace,
        request ->
            owner
                .readPublishedHelpTopics(request.canonicalTenantId(), request.canonicalVersionId())
                .map(topics -> PublishedRealmEntryPolicyReadGrpcCodec.toResponse(request, topics)));
  }

  @Override
  public void readPublishedThings(
      ReadPublishedThingsRequest wire, StreamObserver<ReadPublishedThingsResponse> observer) {
    readPart(
        observer,
        "things",
        () -> PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire),
        PublishedRealmEntryPolicyReadGrpcCodec.ListRequest::targetNamespace,
        request ->
            owner
                .readPublishedThings(request.canonicalTenantId(), request.canonicalVersionId())
                .map(things -> PublishedRealmEntryPolicyReadGrpcCodec.toResponse(request, things)));
  }

  /** Reads one part of a published version for Game Session in this namespace. */
  private <Q, R> void readPart(
      StreamObserver<R> observer,
      String part,
      Supplier<Q> decode,
      Function<Q, String> targetNamespace,
      Function<Q, Optional<R>> read) {
    if (!requireGameSessionPeer(observer)) return;

    final Q request;
    try {
      request = decode.get();
    } catch (RuntimeException malformed) {
      fail(observer, Status.INVALID_ARGUMENT, "Canonical schema-1 " + part + " read required");
      return;
    }
    if (!namespace.equals(targetNamespace.apply(request))) {
      fail(observer, Status.PERMISSION_DENIED, part + " target namespace differs from peer");
      return;
    }

    final Optional<R> response;
    try {
      response = read.apply(request);
    } catch (DataAccessException
        | org.jooq.exception.DataAccessException
        | TransactionException unavailable) {
      fail(observer, Status.UNAVAILABLE, "Published " + part + " owner storage unavailable");
      return;
    } catch (IllegalArgumentException | IllegalStateException inconsistent) {
      fail(observer, Status.FAILED_PRECONDITION, "Published " + part + " are inconsistent");
      return;
    } catch (RuntimeException unexpected) {
      fail(observer, Status.INTERNAL, "Published " + part + " read failed");
      return;
    }
    if (response.isEmpty()) {
      fail(observer, Status.NOT_FOUND, "Published " + part + " not found");
      return;
    }
    observer.onNext(response.orElseThrow());
    observer.onCompleted();
  }

  private boolean requireGameSessionPeer(StreamObserver<?> observer) {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    String expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/game-session-service";
    if (peer == null
        || !peer.uri().equals(expectedPeer)
        || !peer.namespace().equals(namespace)
        || !peer.service().equals("game-session-service")
        || SessionContext.hasAuthenticatedCallerContext()) {
      fail(
          observer,
          Status.PERMISSION_DENIED,
          "Verified same-namespace Game Session workload without end-user context required");
      return false;
    }
    return true;
  }

  private static boolean containsSelector(
      PublishedRealmEntryPolicySetEvidence evidence, String worldSlug, String realmSlug) {
    return evidence.policies().stream()
        .anyMatch(policy ->
            policy.policy().worldSlug().equals(worldSlug)
                && policy.policy().realmSlug().equals(realmSlug));
  }

  private static void requireExactTarget(
      java.util.UUID tenantId,
      java.util.UUID versionId,
      net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof target) {
    if (!target.canonicalTenantId().equals(tenantId)
        || !target.canonicalVersionId().equals(versionId)) {
      throw new IllegalStateException("Published policy owner returned a different target");
    }
  }

  private static void fail(StreamObserver<?> observer, Status status, String message) {
    observer.onError(status.withDescription(message).asRuntimeException());
  }
}
