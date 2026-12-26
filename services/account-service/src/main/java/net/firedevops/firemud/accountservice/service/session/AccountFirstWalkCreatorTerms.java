package net.firedevops.firemud.accountservice.service.session;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.hostedterms.AccountDeploymentEnvironmentBoundaryProvider;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEncoding;
import net.firedevops.firemud.accountservice.hostedterms.HostedTermsEnvironmentBinding.CurrentEnvironmentBoundary;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;

/** The installer's mounted creator terms and the environment they are for. */
final class AccountFirstWalkCreatorTerms {
  private static final String MOUNT = "creator-terms";
  private static final Set<String> TERMS =
      Set.of(
          "publicationRequestId",
          "bindingRequestId",
          "hostedScopeId",
          "operatorLegalIdentity",
          "operatorIdentityVersion",
          "publicationEvidenceReference",
          "noticeEvidenceReference",
          "effectiveAt",
          "adultStatement",
          "adultStatementPolicyReference",
          "adultStatementPolicyVersion");
  private static final Set<String> ENVIRONMENT =
      Set.of("namespace", "clusterUid", "namespaceUid", "observationId");

  private AccountFirstWalkCreatorTerms() {}

  static AccountDevCreatorTermsInstallation.Terms terms(FirstWalkWorkload workload) {
    var path = MOUNT + "/terms.json";
    var fields =
        AccountFirstWalkMounts.json(
            workload.file(MOUNT, "terms.json", 16 * 1024),
            path,
            "firemud-first-walk-creator-terms/v1",
            TERMS);
    Instant effectiveAt;
    try {
      effectiveAt = Instant.parse(fields.text("effectiveAt"));
    } catch (DateTimeException malformed) {
      throw fields.invalid("effectiveAt");
    }
    var document =
        workload.file(
            MOUNT, "document", AccountDevCreatorTermsInstallation.Terms.MAX_DOCUMENT_BYTES);
    try {
      return new AccountDevCreatorTermsInstallation.Terms(
          fields.uuid("publicationRequestId"),
          fields.uuid("bindingRequestId"),
          fields.uuid("hostedScopeId"),
          fields.text("operatorLegalIdentity"),
          fields.positive("operatorIdentityVersion"),
          document,
          fields.text("publicationEvidenceReference"),
          fields.text("noticeEvidenceReference"),
          effectiveAt,
          fields.text("adultStatement"),
          fields.text("adultStatementPolicyReference"),
          fields.positive("adultStatementPolicyVersion"));
    } catch (IllegalArgumentException invalid) {
      throw FirstWalkWorkload.refused(path + " or the document beside it is not acceptable");
    }
  }

  /** Refuses an environment file that was written for another cluster or namespace. */
  static AccountDeploymentEnvironmentBoundaryProvider environment(
      FirstWalkWorkload workload, AccountJwtJwksApiBinding api) {
    byte[] evidence = workload.file(MOUNT, "environment.json", 4 * 1024);
    var fields =
        AccountFirstWalkMounts.json(
            evidence,
            MOUNT + "/environment.json",
            "firemud-first-walk-environment/v1",
            ENVIRONMENT);
    var cluster = fields.uuid("clusterUid").toString();
    var namespace = fields.uuid("namespaceUid").toString();
    var actual = api.current();
    if (!FirstWalkWorkload.NAMESPACE.equals(fields.text("namespace"))
        || !cluster.equals(actual.expectedClusterIncarnationUid())
        || !namespace.equals(actual.expectedNamespaceUid())) {
      throw FirstWalkWorkload.refused(MOUNT + "/environment.json is for another installation");
    }
    var boundary = FirstWalkWorkload.NAMESPACE + "/" + cluster + "/" + namespace;
    var event = "playable-dev-environment/" + fields.uuid("observationId");
    var digest = HostedTermsEncoding.digest(evidence);
    return new AccountDeploymentEnvironmentBoundaryProvider(
        boundary,
        AccountDevOperatorInvocation.URI,
        event,
        digest,
        new CurrentEnvironmentBoundary(
            boundary, AccountDevOperatorInvocation.URI, event, evidence, digest));
  }
}
