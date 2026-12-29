package unit.net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.UnknownFieldSet;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.AuthenticateRequest;
import net.firedevops.firemud.account.v1.AuthenticateResponse;
import net.firedevops.firemud.account.v1.FirstPartyConnectLogin;
import net.firedevops.firemud.account.v1.GameplayLoginSourceContext;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ParsedBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding.Binding;
import net.firedevops.firemud.accountservice.dto.AccountAuthEvidenceBundle;
import net.firedevops.firemud.accountservice.dto.CanonicalGameplayLoginRequest;
import net.firedevops.firemud.accountservice.dto.InitialGameplayLoginResult;
import net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationResponseEnvelopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationResponseEnvelopeRepository.RecoveredCredential;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountConnectTokenLoginVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAuthenticateReceiver;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayCanonicalLoginOwner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayPrimaryCredentialVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureScope;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

/** Controlled peer/owner fixture proof; no authenticated transport or issuer-custody claim. */
class AccountGameplayAuthenticateReceiverTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/test/sa/game-session-service";
  private static final UUID ACCOUNT_ID = UUID.fromString("4cae05e8-7a6b-4b14-9d44-665e3eec450b");
  private static final UUID REQUEST_ID = UUID.fromString("1ee95a1e-83f2-4a63-a7ba-6288e246ac76");
  private static final UUID CONTEXT_ID = UUID.fromString("91d13625-0e03-4e46-b82e-18f69f091436");
  private static final UUID TOKEN_JTI = UUID.fromString("2921ba03-bf74-49ac-b24b-a9255f5de308");
  private static final long NOW = Instant.parse("2027-01-15T12:00:00Z").getEpochSecond();
  private final AccountGameplayCanonicalLoginOwner owner =
      mock(AccountGameplayCanonicalLoginOwner.class);
  private final AccountGameplayPrimaryCredentialVerifier verifier =
      mock(AccountGameplayPrimaryCredentialVerifier.class);
  private final AccountGameplayAuthenticateReceiver receiver =
      new AccountGameplayAuthenticateReceiver(owner, verifier, "test");

  @Test
  void absentPeerDeniesBeforeInspectingAnyRequestField() {
    var request = mock(AuthenticateRequest.class);
    var observed = call(null, request);
    assertFailure(observed, Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
    verifyNoInteractions(request, owner, verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "spiffe://firemud/ns/other/sa/game-session-service",
        "spiffe://firemud/ns/test/sa/entity-management-service",
        "spiffe://firemud/ns/test/sa/account-service"
      })
  void wrongCertificateDerivedPeerDeniesBeforeRequestInspection(String peer) {
    var request = mock(AuthenticateRequest.class);
    assertFailure(call(peer, request), Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
    verifyNoInteractions(request, owner, verifier);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3, 77})
  void unavailableOrUnsupportedTransportDeniesBeforeCredentialAccess(int mode) {
    var request = mock(AuthenticateRequest.class);
    when(request.hasSourceContext()).thenReturn(true);
    when(request.getSourceContext()).thenReturn(source().setTransportClassValue(mode).build());
    assertFailure(call(WORKLOAD, request), Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
    verify(request, never()).getPassword();
    verify(request, never()).getEmail();
    verifyNoInteractions(owner, verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "missing-leaf",
        "wrong-leaf",
        "wrong-workload",
        "stale-owner",
        "wrong-pin",
        "matching"
      })
  void installedFixtureRequiresCurrentCapabilityAndExactTlsPeer(String evidence, @TempDir Path dir)
      throws Exception {
    String workload = RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN;
    String run = "account-installed-test";
    String project = "firemud-account-installed-test";
    String caSha = "a".repeat(64);
    String claimSha = "b".repeat(64);
    var fixtureLeaf = mock(X509Certificate.class);
    when(fixtureLeaf.getEncoded()).thenReturn(new byte[] {1, 2, 3});
    var fixtureCertificate = GrpcPeerCertificateEvidence.fromCertificate(fixtureLeaf).orElseThrow();
    String leafSha = fixtureCertificate.leafSha256();
    String operation =
        RunOwnedInitialAdmissionFixtureWireCodec.fixtureOperationId(
                claimSha, run, project, leafSha, caSha)
            .toString();
    byte[] capability =
        """
        {"schema":"%s","runId":"%s","composeProjectName":"%s","operationId":"%s","tenantId":7,"gameTemplateId":17,"ownerAccountId":27,"worldSlug":"demo","worldDisplayName":"Demo World","realmSlug":"production","realmDisplayName":"Live Realm","visible":true,"publicProductionRealm":true,"requiresCharacterSelection":false,"stateScope":"SHARED","characterCreationPolicy":"%s","gameSessionLeafSha256":"%s","gameSessionUriSan":"%s","caCertificateSha256":"%s","worldManagementUriSan":"%s","worldManagementLeafSha256":"%s","claimDigest":"%s"}%n\
        """
            .formatted(
                RunOwnedInitialAdmissionFixtureWireCodec.CAPABILITY_SCHEMA,
                run,
                project,
                operation,
                RunOwnedInitialAdmissionFixtureWireCodec.CHARACTER_CREATION_POLICY,
                leafSha,
                workload,
                caSha,
                RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN,
                "c".repeat(64),
                claimSha)
            .getBytes(StandardCharsets.UTF_8);
    var path = Files.write(dir.resolve("capability.json"), capability);
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r--------"));
    String capabilitySha =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(capability));
    if (evidence.equals("wrong-pin")) {
      capabilitySha = (capabilitySha.charAt(0) == '0' ? "1" : "0") + capabilitySha.substring(1);
    }

    var api = mock(AccountJwtJwksApiBinding.class);
    var materializer = mock(AccountJwtSignerMaterializerTrustBinding.class);
    var serving = mock(ParsedBinding.class);
    var materializerOwner = mock(Binding.class);
    when(serving.namespace()).thenReturn("dev");
    when(serving.environmentId()).thenReturn("installed");
    when(serving.clusterId()).thenReturn("kind");
    when(serving.expectedClusterIncarnationUid()).thenReturn(ACCOUNT_ID.toString());
    when(serving.expectedNamespaceUid()).thenReturn(CONTEXT_ID.toString());
    when(materializerOwner.namespace()).thenReturn("dev");
    when(materializerOwner.environmentId()).thenReturn("installed");
    when(materializerOwner.clusterId()).thenReturn("kind");
    when(materializerOwner.expectedClusterIncarnationUid()).thenReturn(ACCOUNT_ID.toString());
    when(materializerOwner.expectedNamespaceUid())
        .thenReturn(evidence.equals("stale-owner") ? REQUEST_ID.toString() : CONTEXT_ID.toString());
    when(api.current()).thenReturn(serving);
    when(materializer.current()).thenReturn(Optional.of(materializerOwner));
    var scope =
        new AccountInstalledFixtureScope(
            api, materializer, "dev", run, project, path, capabilitySha);
    var adapter = new AccountGameplayAuthenticateReceiver(owner, verifier, "dev", null, scope);
    var request = mock(AuthenticateRequest.class);
    when(request.hasSourceContext()).thenReturn(true);
    var source =
        source()
            .setTransportClass(
                GameplayLoginTransportClass
                    .GAMEPLAY_LOGIN_TRANSPORT_CLASS_RUN_OWNED_FIXTURE_WEBSOCKET)
            .build();
    when(request.getSourceContext()).thenReturn(source);
    var wrongLeaf = mock(X509Certificate.class);
    when(wrongLeaf.getEncoded()).thenReturn(new byte[] {4, 5, 6});
    var certificate =
        switch (evidence) {
          case "missing-leaf" -> null;
          case "wrong-leaf" -> GrpcPeerCertificateEvidence.fromCertificate(wrongLeaf).orElseThrow();
          default -> fixtureCertificate;
        };
    var peer =
        GrpcPeerIdentity.parseUri(evidence.equals("wrong-workload") ? WORKLOAD : workload)
            .orElseThrow();
    var observed = new Observed();
    var context =
        Context.current()
            .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
            .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, certificate);
    if (evidence.equals("matching")) {
      var matching = request().setSourceContext(source).build();
      var authenticated = result(workload);
      when(owner.authenticate(any(), eq(workload), eq(verifier))).thenReturn(authenticated);
      context.run(() -> adapter.authenticate(matching, observed));
      assertThat(observed.failure).isNull();
      assertThat(observed.completed).isTrue();
      assertThat(observed.responses.size()).isEqualTo(1);
      var response = observed.responses.getFirst();
      assertThat(response.hasError()).isFalse();
      assertThat(
              response
                  .getAuthToken()
                  .equals(new String(authenticated.compactJwtBytes(), StandardCharsets.US_ASCII)))
          .isTrue();
      when(materializerOwner.expectedNamespaceUid()).thenReturn(REQUEST_ID.toString());
      var stale = new Observed();
      context.run(() -> adapter.authenticate(request, stale));
      assertFailure(stale, Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
      verify(request, never()).getEmail();
      verify(request, never()).getPassword();

      var captured = ArgumentCaptor.forClass(CanonicalGameplayLoginRequest.class);
      verify(owner).authenticate(captured.capture(), eq(workload), eq(verifier));
      assertThat(captured.getValue().sourceContext().transportClass())
          .isEqualTo("run_owned_fixture_websocket");
      return;
    }
    context.run(() -> adapter.authenticate(request, observed));
    assertFailure(observed, Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
    verify(request, never()).getEmail();
    verify(request, never()).getPassword();
    verifyNoInteractions(owner, verifier);
  }

  @Test
  void missingSourceDeniesBeforeCredentialAccess() {
    var request = mock(AuthenticateRequest.class);
    assertFailure(call(WORKLOAD, request), Status.Code.PERMISSION_DENIED, "PERMISSION_DENIED");
    verify(request, never()).getPassword();
    verifyNoInteractions(owner, verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "42",
        "00000000-0000-0000-0000-000000000000",
        "1ee95a1e-83f2-1a63-a7ba-6288e246ac76",
        "1EE95A1E-83F2-4A63-A7BA-6288E246AC76"
      })
  void requestAndContextIdsRequireExactCanonicalV4(String invalidId) {
    assertFailure(
        call(WORKLOAD, request().setRequestId(invalidId).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    assertFailure(
        call(WORKLOAD, request().setSourceContext(source().setCallerContextId(invalidId)).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    verifyNoInteractions(owner, verifier);
  }

  @Test
  void boundedSourceAndCredentialInputsAndUnknownFieldsDenyBeforeOwner() {
    for (String address : List.of("", " 203.0.113.10", "203.0.113.10\n", "a".repeat(257))) {
      assertFailure(
          call(
              WORKLOAD,
              request().setSourceContext(source().setCanonicalClientAddress(address)).build()),
          Status.Code.INVALID_ARGUMENT,
          "INVALID_ARGUMENT");
    }
    assertFailure(
        call(WORKLOAD, request().setPassword("a".repeat(1025)).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    assertFailure(
        call(WORKLOAD, request().setEmail("a".repeat(321)).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();
    assertFailure(
        call(WORKLOAD, request().setUnknownFields(unknown).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    assertFailure(
        call(WORKLOAD, request().setSourceContext(source().setUnknownFields(unknown)).build()),
        Status.Code.INVALID_ARGUMENT,
        "INVALID_ARGUMENT");
    verifyNoInteractions(owner, verifier);
  }

  @Test
  void browserLoginAcceptsOnlyAConnectLoginAndNeverMixesCredentialKinds() {
    var logins = mock(AccountConnectTokenLoginVerifier.class);
    var browser =
        new AccountGameplayAuthenticateReceiver(owner, verifier, "test", null, null, logins);
    var connect =
        FirstPartyConnectLogin.newBuilder()
            .setAccountId(ACCOUNT_ID.toString())
            .setConnectTokenJti(TOKEN_JTI.toString())
            .build();
    var web =
        source()
            .setTransportClass(
                GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_FIRST_PARTY_WEB);
    var bare = request().clearEmail().clearPassword().setSourceContext(web);
    for (var refused :
        List.of(
            bare.clone().build(),
            request().setSourceContext(web).build(),
            request().setSourceContext(web).setConnectLogin(connect).build(),
            request().setConnectLogin(connect).build(),
            bare.clone().setConnectLogin(connect.toBuilder().setAccountId("1")).build(),
            bare.clone().setConnectLogin(connect.toBuilder().setConnectTokenJti("1")).build())) {
      assertFailure(
          call(browser, WORKLOAD, refused), Status.Code.INVALID_ARGUMENT, "INVALID_ARGUMENT");
    }
    // Switched off, the same well-formed browser LOGIN is refused before anything is read.
    assertFailure(
        call(WORKLOAD, bare.clone().setConnectLogin(connect).build()),
        Status.Code.PERMISSION_DENIED,
        "PERMISSION_DENIED");
    verifyNoInteractions(owner, verifier, logins);
  }

  @Test
  void browserLoginUsesItsConnectTokenInsteadOfThePassword() {
    var logins = mock(AccountConnectTokenLoginVerifier.class);
    var connect = mock(AccountGameplayCanonicalLoginOwner.CredentialVerifier.class);
    var result = result();
    when(logins.email(ACCOUNT_ID)).thenReturn(Optional.of("player@example.com"));
    when(logins.forLogin(REQUEST_ID, ACCOUNT_ID, TOKEN_JTI)).thenReturn(connect);
    when(owner.authenticate(any(), eq(WORKLOAD), eq(connect))).thenReturn(result);

    var observed = call(browser(logins), WORKLOAD, browserLogin());

    assertThat(observed.failure).isNull();
    assertThat(observed.completed).isTrue();
    assertThat(observed.responses).hasSize(1);
    assertThat(observed.responses.getFirst().hasError()).isFalse();
    assertThat(observed.responses.getFirst().getAccountId()).isEqualTo(ACCOUNT_ID.toString());
    var captured = ArgumentCaptor.forClass(CanonicalGameplayLoginRequest.class);
    verify(owner).authenticate(captured.capture(), eq(WORKLOAD), eq(connect));
    assertThat(captured.getValue().sourceContext().transportClass()).isEqualTo("first_party_web");
    assertThat(captured.getValue().credential().equals(TOKEN_JTI.toString())).isTrue();
    verifyNoInteractions(verifier);
  }

  @Test
  void browserLoginReportsAFailedAccountReadLikeAnyOtherStorageFailure() {
    var logins = mock(AccountConnectTokenLoginVerifier.class);
    var disconnected = new SQLException("private-secret", "08006");
    when(logins.email(ACCOUNT_ID))
        .thenThrow(new DataAccessResourceFailureException("private-secret", disconnected))
        .thenThrow(new CannotCreateTransactionException("private-secret", disconnected))
        .thenThrow(new IllegalStateException("private-secret"));
    for (int attempt = 0; attempt < 2; attempt++) {
      assertFailure(
          call(browser(logins), WORKLOAD, browserLogin()),
          Status.Code.UNAVAILABLE,
          AuthenticationErrorCodes.UNAVAILABLE);
    }
    assertFailure(
        call(browser(logins), WORKLOAD, browserLogin()), Status.Code.INTERNAL, "INTERNAL");
    verifyNoInteractions(owner, verifier);
  }

  private AccountGameplayAuthenticateReceiver browser(AccountConnectTokenLoginVerifier logins) {
    return new AccountGameplayAuthenticateReceiver(owner, verifier, "test", null, null, logins);
  }

  private static AuthenticateRequest browserLogin() {
    return request()
        .clearEmail()
        .clearPassword()
        .setSourceContext(
            source()
                .setTransportClass(
                    GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_FIRST_PARTY_WEB))
        .setConnectLogin(
            FirstPartyConnectLogin.newBuilder()
                .setAccountId(ACCOUNT_ID.toString())
                .setConnectTokenJti(TOKEN_JTI.toString()))
        .build();
  }

  @Test
  void exactOwnerAggregateIsProjectedWithoutNumericFallbackOrDroppedEvidence() {
    var result = result();
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier))).thenReturn(result);
    var observed = call(WORKLOAD, request().build());
    assertThat(observed.failure).isNull();
    assertThat(observed.completed).isTrue();
    assertThat(observed.responses).hasSize(1);
    var response = observed.responses.getFirst();
    assertThat(response.hasError()).isFalse();
    // Compare as a boolean so failed assertions never print the compact credential.
    assertThat(
            response
                .getAuthToken()
                .equals(new String(result.compactJwtBytes(), StandardCharsets.US_ASCII)))
        .isTrue();
    assertThat(response.getAccountId()).isEqualTo(ACCOUNT_ID.toString());
    assertThat(response.getRequestId()).isEqualTo(result.requestId().toString());
    assertThat(response.getCallerContextId()).isEqualTo(result.callerContextId().toString());
    assertThat(response.getTokenJti()).isEqualTo(result.tokenJti().toString());
    assertThat(response.getTokenSha256()).isEqualTo(result.tokenSha256());
    assertThat(response.getTokenProfile()).isEqualTo(result.profile());
    assertThat(response.getIssuedAtEpochSeconds()).isEqualTo(result.issuedAtEpochSecond());
    assertThat(response.getNotBeforeEpochSeconds()).isEqualTo(result.notBeforeEpochSecond());
    assertThat(response.getExpiresAtEpochSeconds()).isEqualTo(result.expiresAtEpochSecond());
    assertThat(response.getTokenGeneration()).isEqualTo(result.tokenGeneration());
    assertThat(response.getIssuanceFence()).isEqualTo(result.issuanceFence());
    assertThat(response.getAuthorityTupleCanonicalJson().toByteArray())
        .containsExactly(result.authorityTupleCanonicalJson());
    assertThat(response.getOutboxCheckpointsCanonicalJson().toByteArray())
        .containsExactly(result.outboxCheckpointsCanonicalJson());
    assertThat(response.getOutboxSourceEventEvidenceCanonicalJson().toByteArray())
        .containsExactly(result.outboxSourceEventEvidenceCanonicalJson());
    var captured = ArgumentCaptor.forClass(CanonicalGameplayLoginRequest.class);
    verify(owner).authenticate(captured.capture(), eq(WORKLOAD), eq(verifier));
    assertThat(captured.getValue().requestId()).isEqualTo(REQUEST_ID);
    assertThat(captured.getValue().sourceContext().contextId()).isEqualTo(CONTEXT_ID);
    assertThat(captured.getValue().sourceContext().canonicalClientAddress())
        .isEqualTo("203.0.113.10");
    assertThat(captured.getValue().sourceContext().transportClass()).isEqualTo("trusted_tcp_proxy");
    assertThat(captured.getValue().credential().equals("secret")).isTrue();
    verifyNoInteractions(verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        AuthenticationErrorCodes.INVALID_CREDENTIALS,
        AuthenticationErrorCodes.ACCOUNT_LOCKED,
        AuthenticationErrorCodes.RETRY_LATER
      })
  void producedCredentialDenialContainsOnlyBoundedErrorAndNoTokenAggregate(String code) {
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier)))
        .thenThrow(new AuthenticationException(code, "private-secret-private-token"));
    var observed = call(WORKLOAD, request().build());
    assertThat(observed.failure).isNull();
    assertThat(observed.completed).isTrue();
    assertThat(observed.responses).hasSize(1);
    assertErrorOnly(observed.responses.getFirst(), code);
  }

  @Test
  void exactRequestConflictAndExpiredRecoveryAreProducedTokenFreeOutcomes() {
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier)))
        .thenThrow(
            new AccountGameplayDelegationResponseEnvelopeRepository.IdempotencyConflictException())
        .thenThrow(new AccountGameplayDelegationIssuanceRepository.IdempotencyConflictException())
        .thenThrow(
            new AccountGameplayDelegationResponseEnvelopeRepository
                .ResponseRecoveryExpiredException());
    for (String code :
        List.of("IDEMPOTENCY_CONFLICT", "IDEMPOTENCY_CONFLICT", "RESPONSE_RECOVERY_EXPIRED")) {
      var observed = call(WORKLOAD, request().build());
      assertThat(observed.failure).isNull();
      assertThat(observed.completed).isTrue();
      assertErrorOnly(observed.responses.getFirst(), code);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        AuthenticationErrorCodes.UNAVAILABLE,
        AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE
      })
  void authorityFailureUsesNonOkTransportWithBoundedStructuredDetail(String code) {
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier)))
        .thenThrow(new AuthenticationException(code, "private-secret-private-token"));
    assertFailure(call(WORKLOAD, request().build()), Status.Code.UNAVAILABLE, code);
  }

  @Test
  void unknownFailureAndContradictoryResultCannotProducePartialCredential() {
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier)))
        .thenThrow(new IllegalStateException("private-secret-private-token"));
    assertFailure(call(WORKLOAD, request().build()), Status.Code.INTERNAL, "INTERNAL");
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier))).thenReturn(null);
    assertFailure(call(WORKLOAD, request().build()), Status.Code.INTERNAL, "INTERNAL");
    var contradictory = mock(InitialGameplayLoginResult.class);
    when(contradictory.requestId()).thenReturn(UUID.randomUUID());
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier))).thenReturn(contradictory);
    assertFailure(call(WORKLOAD, request().build()), Status.Code.INTERNAL, "INTERNAL");
    verify(contradictory, never()).compactJwtBytes();
  }

  @Test
  void staleAuthorityCannotReturnAPartialSuccess() {
    when(owner.authenticate(any(), eq(WORKLOAD), eq(verifier)))
        .thenThrow(new AccountGameplayDelegationIssuanceRepository.StaleAuthorityException());
    assertFailure(
        call(WORKLOAD, request().build()), Status.Code.FAILED_PRECONDITION, "FAILED_PRECONDITION");
  }

  @Test
  void cancelledCallDeniesBeforeRequestInspectionOrOwnerMutation() {
    var request = mock(AuthenticateRequest.class);
    var cancelled = Context.current().withCancellation();
    cancelled.cancel(new IllegalStateException("private-secret-private-token"));
    cancelled.run(() -> assertFailure(call(WORKLOAD, request), Status.Code.CANCELLED, "CANCELLED"));
    verifyNoInteractions(request, owner, verifier);
  }

  @Test
  void receiverIsNotRegisteredAsSpringComponent() {
    assertThat(
            AnnotatedElementUtils.hasAnnotation(
                AccountGameplayAuthenticateReceiver.class, Component.class))
        .isFalse();
  }

  private Observed call(String peer, AuthenticateRequest request) {
    return call(receiver, peer, request);
  }

  private static Observed call(
      AccountGameplayAuthenticateReceiver receiver, String peer, AuthenticateRequest request) {
    var observed = new Observed();
    GrpcPeerIdentity identity = peer == null ? null : GrpcPeerIdentity.parseUri(peer).orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, identity)
        .run(() -> receiver.authenticate(request, observed));
    return observed;
  }

  @Test
  void disposalAuthenticatesPeerBeforeReadingIdentityAndReturnsOnlyLifecycleEvidence() {
    var disposal =
        mock(
            net.firedevops.firemud.accountservice.service.session
                .AccountInitialGameplayLoginDisposalOwner.class);
    var adapter = new AccountGameplayAuthenticateReceiver(owner, verifier, "test", disposal);
    var inaccessible =
        mock(net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.class);
    var denied = new DisposalObserved();
    adapter.retireInitialGameplayLogin(inaccessible, denied);
    assertThat(Status.fromThrowable(denied.failure).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(inaccessible, disposal);
    var request =
        net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.newBuilder()
            .setRequestId(REQUEST_ID.toString())
            .setCallerContextId(CONTEXT_ID.toString())
            .build();
    var canonical =
        new net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalRequest(
            REQUEST_ID, CONTEXT_ID, null);
    UUID operation = UUID.randomUUID();
    when(disposal.retire(canonical, WORKLOAD))
        .thenReturn(
            new net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult(
                REQUEST_ID,
                CONTEXT_ID,
                operation,
                net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult
                    .Disposition.PENDING));
    var observed = new DisposalObserved();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(WORKLOAD).orElseThrow())
        .run(() -> adapter.retireInitialGameplayLogin(request, observed));
    assertThat(observed.failure).isNull();
    assertThat(observed.response.getDisposalOperationId()).isEqualTo(operation.toString());
    assertThat(observed.response.getDisposition())
        .isEqualTo(
            net.firedevops.firemud.account.v1.InitialGameplayLoginDisposalDisposition
                .INITIAL_GAMEPLAY_LOGIN_DISPOSAL_DISPOSITION_PENDING);
    assertThat(observed.completed).isTrue();
    verifyNoInteractions(owner, verifier);
  }

  @ParameterizedTest
  @ValueSource(strings = {"null", "request", "context"})
  void disposalRejectsInvalidOwnerResultAsInternal(String invalidIdentity) {
    var disposal =
        mock(
            net.firedevops.firemud.accountservice.service.session
                .AccountInitialGameplayLoginDisposalOwner.class);
    var adapter = new AccountGameplayAuthenticateReceiver(owner, verifier, "test", disposal);
    var request =
        net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.newBuilder()
            .setRequestId(REQUEST_ID.toString())
            .setCallerContextId(CONTEXT_ID.toString())
            .build();
    var result =
        switch (invalidIdentity) {
          case "null" -> null;
          case "request" ->
              new net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult(
                  UUID.randomUUID(),
                  CONTEXT_ID,
                  UUID.randomUUID(),
                  net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult
                      .Disposition.PENDING);
          case "context" ->
              new net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult(
                  REQUEST_ID,
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult
                      .Disposition.PENDING);
          default -> throw new AssertionError("Unexpected invalid identity case");
        };
    when(disposal.retire(any(), eq(WORKLOAD))).thenReturn(result);
    var observed = new DisposalObserved();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(WORKLOAD).orElseThrow())
        .run(() -> adapter.retireInitialGameplayLogin(request, observed));

    assertThat(Status.fromThrowable(observed.failure).getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(observed.failure.getMessage())
        .doesNotContain(REQUEST_ID.toString(), CONTEXT_ID.toString());
    assertThat(observed.response).isNull();
    assertThat(observed.completed).isFalse();
  }

  @Test
  void disposalRejectsIncompleteWitnessAndRedactsOwnerFailure() {
    var disposal =
        mock(
            net.firedevops.firemud.accountservice.service.session
                .AccountInitialGameplayLoginDisposalOwner.class);
    var adapter = new AccountGameplayAuthenticateReceiver(owner, verifier, "test", disposal);
    var request =
        net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.newBuilder()
            .setRequestId(REQUEST_ID.toString())
            .setCallerContextId(CONTEXT_ID.toString());
    var incomplete = new DisposalObserved();
    var peer = GrpcPeerIdentity.parseUri(WORKLOAD).orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() ->
            adapter.retireInitialGameplayLogin(
                request
                    .clone()
                    .setTokenWitness(
                        net.firedevops.firemud.account.v1.InitialGameplayLoginTokenWitness
                            .newBuilder()
                            .setTokenJti(TOKEN_JTI.toString()))
                    .build(),
                incomplete));
    assertThat(Status.fromThrowable(incomplete.failure).getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(disposal);
    when(disposal.retire(any(), eq(WORKLOAD)))
        .thenThrow(new IllegalStateException("private-secret private-token"));
    var unavailable = new DisposalObserved();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> adapter.retireInitialGameplayLogin(request.build(), unavailable));
    assertThat(Status.fromThrowable(unavailable.failure).getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(unavailable.failure.getMessage()).doesNotContain("private-secret", "private-token");
    assertThat(unavailable.response).isNull();
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.Disposition
          .class)
  void disposalProjectsClosedProofVariantsWithoutExposingOwnerEvidence(
      net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.Disposition
          disposition) {
    // Controlled owner result fixture only; NO_TOKEN production still needs protected history.
    var disposal =
        mock(
            net.firedevops.firemud.accountservice.service.session
                .AccountInitialGameplayLoginDisposalOwner.class);
    var adapter = new AccountGameplayAuthenticateReceiver(owner, verifier, "test", disposal);
    var kind =
        switch (disposition) {
          case PENDING ->
              net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.ProofKind
                  .NONE;
          case RETIRED ->
              net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.ProofKind
                  .PHYSICAL_TOKEN_DENIAL;
          case NO_TOKEN ->
              net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.ProofKind
                  .NO_ISSUANCE_BINDING;
          case EXPIRED ->
              net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult.ProofKind
                  .GUARD_WINDOW_ELAPSED;
        };
    var result =
        new net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult(
            REQUEST_ID, CONTEXT_ID, UUID.randomUUID(), disposition, kind);
    when(disposal.retire(any(), eq(WORKLOAD))).thenReturn(result);
    var observed = new DisposalObserved();
    var request =
        net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.newBuilder()
            .setRequestId(REQUEST_ID.toString())
            .setCallerContextId(CONTEXT_ID.toString())
            .build();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(WORKLOAD).orElseThrow())
        .run(() -> adapter.retireInitialGameplayLogin(request, observed));
    assertThat(observed.failure).isNull();
    assertThat(observed.response.getProofKindValue()).isEqualTo(kind.ordinal());
    assertThat(observed.response.getDispositionValue()).isEqualTo(disposition.ordinal() + 1);
    assertThat(observed.response.getAllFields())
        .hasSize(
            disposition
                    == net.firedevops.firemud.accountservice.dto.InitialGameplayLoginDisposalResult
                        .Disposition.PENDING
                ? 4
                : 5);
    verifyNoInteractions(owner, verifier);
  }

  private static final class DisposalObserved
      implements StreamObserver<
          net.firedevops.firemud.account.v1.RetireInitialGameplayLoginResponse> {
    private net.firedevops.firemud.account.v1.RetireInitialGameplayLoginResponse response;
    private Throwable failure;
    private boolean completed;

    @Override
    public void onNext(net.firedevops.firemud.account.v1.RetireInitialGameplayLoginResponse value) {
      response = value;
    }

    @Override
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification =
            "Retain the exact StreamObserver error for transport and bounded-detail assertions.")
    public void onError(Throwable value) {
      failure = value;
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }

  private static AuthenticateRequest.Builder request() {
    return AuthenticateRequest.newBuilder()
        .setRequestId(REQUEST_ID.toString())
        .setEmail("player@example.com")
        .setPassword("secret")
        .setSourceContext(source());
  }

  private static GameplayLoginSourceContext.Builder source() {
    return GameplayLoginSourceContext.newBuilder()
        .setCallerContextId(CONTEXT_ID.toString())
        .setCanonicalClientAddress("203.0.113.10")
        .setTransportClass(
            GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_TRUSTED_TCP_PROXY);
  }

  private static void assertErrorOnly(AuthenticateResponse response, String code) {
    assertThat(response.hasError()).isTrue();
    assertThat(response.getError().getCode()).isEqualTo(code);
    assertThat(response.getError().getMessage()).doesNotContain("private-secret", "private-token");
    assertThat(
            response.toBuilder()
                .clearError()
                .build()
                .equals(AuthenticateResponse.getDefaultInstance()))
        .isTrue();
  }

  private static void assertFailure(Observed observed, Status.Code status, String code) {
    assertThat(observed.responses).isEmpty();
    assertThat(observed.completed).isFalse();
    assertThat(Status.fromThrowable(observed.failure).getCode()).isEqualTo(status);
    var detail = StatusProto.fromThrowable(observed.failure);
    assertThat(detail).isNotNull();
    assertThat(detail.getDetailsCount()).isEqualTo(1);
    try {
      ErrorDetail error = detail.getDetails(0).unpack(ErrorDetail.class);
      assertThat(error.getCode()).isEqualTo(code);
      assertThat(error.getMessage()).doesNotContain("private-secret", "private-token");
    } catch (com.google.protobuf.InvalidProtocolBufferException failure) {
      throw new AssertionError("Expected bounded authentication error detail", failure);
    }
  }

  private static InitialGameplayLoginResult result() {
    return result(WORKLOAD);
  }

  /** Same controlled owner-evidence construction used by the canonical LOGIN owner unit proof. */
  private static InitialGameplayLoginResult result(String workload) {
    var recovered = mock(RecoveredCredential.class);
    when(recovered.compactJwtBytes())
        .thenAnswer(invocation -> "header.payload.signature".getBytes(StandardCharsets.US_ASCII));
    when(recovered.accountId()).thenReturn(ACCOUNT_ID);
    when(recovered.tokenJti()).thenReturn(TOKEN_JTI);
    when(recovered.tokenSha256()).thenReturn("a".repeat(64));
    when(recovered.profile()).thenReturn(GameSessionAccountDelegationProfile.PROFILE);
    when(recovered.expiresAtEpochSecond())
        .thenReturn(NOW + GameSessionAccountDelegationProfile.MAX_TOKEN_LIFETIME_SECONDS);
    when(recovered.authEvidenceBundle())
        .thenReturn(
            AccountAuthEvidenceBundle.fromOwnerEvaluation(
                new AccountAuthEvidenceBundle.OwnerEvaluation(
                    new AccountAuthEvidenceBundle.BundleReference("1", "1", "1", "12345678"),
                    "b".repeat(64),
                    "c".repeat(64),
                    ACCOUNT_ID,
                    new AccountAuthEvidenceBundle.OperationIdentity(
                        UUID.randomUUID(),
                        REQUEST_ID,
                        "d".repeat(64),
                        workload,
                        CONTEXT_ID,
                        ACCOUNT_ID),
                    new AccountAuthEvidenceBundle.TokenIdentity(
                        TOKEN_JTI,
                        1L,
                        NOW,
                        NOW,
                        NOW + GameSessionAccountDelegationProfile.MAX_TOKEN_LIFETIME_SECONDS),
                    GameSessionAccountDelegationProfile.authorityTuple(1L, 1L),
                    1L,
                    new AccountAuthEvidenceBundle.AuthoritySourceVersions(1L, 1L, 1L),
                    new AccountAuthEvidenceBundle.AccountIdentitySource(
                        42L, AccountIdentityProvenance.ACCOUNT_DATABASE_INSERT, 42L),
                    List.of(
                        new AccountAuthEvidenceBundle.OutboxCheckpoint(
                            "account:auth-authority:v1:account/" + ACCOUNT_ID, 0L, null, null),
                        new AccountAuthEvidenceBundle.OutboxCheckpoint(
                            "account:auth-authority:v1:issuer/firemud-account-service",
                            1L,
                            "issuer-event-1",
                            "sha256:" + "e".repeat(64))))));
    return InitialGameplayLoginResult.fromRecoveredCredential(recovered);
  }

  private static final class Observed implements StreamObserver<AuthenticateResponse> {
    private final List<AuthenticateResponse> responses = new ArrayList<>();
    private Throwable failure;
    private boolean completed;

    @Override
    public void onNext(AuthenticateResponse response) {
      responses.add(response);
    }

    @Override
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification =
            "Retain the exact StreamObserver error for transport and bounded-detail assertions.")
    public void onError(Throwable error) {
      failure = error;
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
