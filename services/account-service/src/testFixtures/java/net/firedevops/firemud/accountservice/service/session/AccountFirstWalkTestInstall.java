package net.firedevops.firemud.accountservice.service.session;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import net.firedevops.firemud.test.FirstWalkTestInstall;

/** The files and settings Account alone needs in first-walk mode. Test input only. */
public final class AccountFirstWalkTestInstall {
  public static final String BINDING_ID = "test-only-binding";

  private AccountFirstWalkTestInstall() {}

  /** {@code callers} also get client certificates from the same workload CA. */
  public static FirstWalkTestInstall create(Path directory, String... callers) throws Exception {
    return complete(FirstWalkTestInstall.create(directory, "account-service", callers));
  }

  /** Adds Account's own files and settings to its part of an installation. */
  public static FirstWalkTestInstall complete(FirstWalkTestInstall install) throws Exception {
    var ca = Files.readString(Path.of(install.tls().getCaCert()));
    install.write("account-coordination/username", "account_coord_app");
    install.write("account-coordination/password", "test-only-password");
    install.write("account-coordination/ca.crt", ca);
    install.write("account-abuse-cache/username", "account_cache_app");
    install.write("account-abuse-cache/password", "test-only-password");
    install.write("account-abuse-cache/ca.crt", ca);
    install.write("account-abuse-hmac/key", "1a".repeat(32));
    install.write("start-session-fingerprint/key", "2b".repeat(32));
    install.write("start-session-keyring/keyring", ring('c'));
    install.write("response-envelope/keyring", ring('d'));
    install.write("control-ui-keyring/encryption/keyring", ring('e'));
    install.write("control-ui-keyring/request-mac/keyring", ring('f'));
    install.write(
        "request-digest/keyring",
        "firemud-account-credential-request-digest-keyring-v1\nactive test 4102444800000 "
            + key('g')
            + "\n");
    binding(install, 1, "a".repeat(40));
    install.write("creator-terms/document", "Test-only terms.");
    install.write(
        "creator-terms/environment.json",
        "{\"schema\":\"firemud-first-walk-environment/v1\",\"namespace\":\"playable-dev\","
            + "\"clusterUid\":\""
            + FirstWalkTestInstall.CLUSTER_UID
            + "\",\"namespaceUid\":\""
            + FirstWalkTestInstall.NAMESPACE_UID
            + "\",\"observationId\":\"77777777-7777-4777-8777-777777777777\"}");
    install.write(
        "creator-terms/terms.json",
        "{\"schema\":\"firemud-first-walk-creator-terms/v1\","
            + "\"publicationRequestId\":\"88888888-8888-4888-8888-888888888888\","
            + "\"bindingRequestId\":\"99999999-9999-4999-8999-999999999999\","
            + "\"hostedScopeId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\","
            + "\"operatorLegalIdentity\":\"Test operator\",\"operatorIdentityVersion\":1,"
            + "\"publicationEvidenceReference\":\"test-publication\","
            + "\"noticeEvidenceReference\":\"test-notice\","
            + "\"effectiveAt\":\"2026-01-01T00:00:00Z\",\"adultStatement\":\"Test statement\","
            + "\"adultStatementPolicyReference\":\"test-policy\","
            + "\"adultStatementPolicyVersion\":1}");
    for (var name :
        new String[] {
          "jwt-signer.lifecycle.enabled",
          "jwt-signer.materialization.enabled",
          "jwt-readiness.validation.enabled",
          "public-jwks-read.enabled",
          "gameplay-login.enabled",
          "canonical-realm-admission.enabled",
          "actor-staging-eligibility.enabled",
          "start-session-operator-authorization.enabled"
        }) {
      install.set("firemud.account." + name, "true");
    }
    var root = install.root().toRealPath();
    return install
        .set("firemud.first-walk.coordination-binding-id", BINDING_ID)
        .set("firemud.account.jwt-signer.lifecycle.pod-uid", "33333333-3333-4333-8333-333333333333")
        .set("firemud.account.jwt-signer.lifecycle.pod-ip", "127.0.0.1")
        .set(
            "firemud.account.public-jwks.api-binding-path",
            "/etc/firemud/account-jwt-api/binding.json")
        .set(
            "firemud.account.gameplay-login.coordination.uri",
            "rediss://account_coord_app:test-only-password@"
                + "redis-coord.playable-dev.svc.cluster.local:6380/0")
        .set("firemud.account.gameplay-login.coordination.command-timeout-millis", "1000")
        .set("firemud.account.gameplay-login.coordination.required-local-aof-count", "1")
        .set("firemud.account.gameplay-login.coordination.required-replica-aof-count", "1")
        .set("firemud.account.gameplay-login.coordination.acknowledgement-timeout-millis", "1000")
        .set("firemud.account.gameplay-login.registry-cleanup-margin-millis", "60000")
        .set(
            "firemud.account.gameplay-login.request-digest-keyring-path",
            root.resolve("request-digest").toString())
        .set(
            "firemud.account.response-envelope.keyring-path",
            root.resolve("response-envelope").toString())
        .set(
            "firemud.account.start-session-operator-authorization.response-envelope.keyring-path",
            root.resolve("start-session-keyring").toString())
        .set("firemud.account.start-session-operator-authorization.reference-lifetime", "PT1M")
        .set(
            "firemud.account.start-session-operator-authorization.response-recovery-window",
            "PT30S")
        .set(
            "firemud.account.start-session-operator-authorization.fingerprint-post-expiry-retention",
            "PT24H");
  }

  /** What the install tool writes once it knows the current Coordination primary. */
  public static void binding(FirstWalkTestInstall install, long fence, String runId)
      throws Exception {
    install.write(
        "coordination-binding/binding.json",
        "{\"schema\":\"firemud-first-walk-coordination-binding/v1\",\"bindingId\":\""
            + BINDING_ID
            + "\",\"fence\":"
            + fence
            + ",\"primaryRunId\":\""
            + runId
            + "\"}");
  }

  private static String ring(char seed) {
    return "firemud-account-response-envelope-keyring-v1\nactive test " + key(seed) + "\n";
  }

  private static String key(char seed) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(
            String.valueOf(seed).repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }
}
