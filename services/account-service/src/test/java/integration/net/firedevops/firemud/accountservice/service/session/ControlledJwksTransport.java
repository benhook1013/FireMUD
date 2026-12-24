package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ApiCall;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ApiResponse;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ParsedBinding;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Kubernetes API double that holds only the public JWKS ConfigMap and its two namespaces. */
final class ControlledJwksTransport implements AccountJwtJwksConfigMapClient.ApiSession {
  private final ParsedBinding binding;
  static final String CONFIG_MAP_UID = "44444444-4444-4444-8444-444444444444";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  Map<String, String> data =
      Map.of("jwks.json", "{\"keys\":[]}", "unrelated.txt", "preserve");
  String version = "41";
  int patches;
  boolean unavailable;
  final AtomicBoolean losePatchReply = new AtomicBoolean();
  int lostPatchReplies;
  Runnable projectPublishedData = () -> {};
  Runnable beforePatch = () -> {};
  Runnable afterPatch = () -> {};

  ControlledJwksTransport(ParsedBinding binding) {
    this.binding = binding;
  }

  @Override
  public ParsedBinding binding() {
    return binding;
  }

  @Override
  public ApiResponse send(ApiCall call, byte[] body) {
    try {
      if (unavailable && call == ApiCall.REVIEW_AUTHENTICATED_PRINCIPAL) {
        return response(503, Map.of());
      }
      return switch (call) {
        case REVIEW_AUTHENTICATED_PRINCIPAL ->
            response(
                201,
                Map.of(
                    "apiVersion",
                    "authentication.k8s.io/v1",
                    "kind",
                    "SelfSubjectReview",
                    "status",
                    Map.of("userInfo", Map.of("username", binding.expectedApiUsername()))));
        case READ_KUBE_SYSTEM_NAMESPACE, READ_TARGET_NAMESPACE ->
            response(
                200,
                Map.of(
                    "apiVersion",
                    "v1",
                    "kind",
                    "Namespace",
                    "metadata",
                    Map.of(
                        "name",
                            call == ApiCall.READ_KUBE_SYSTEM_NAMESPACE
                                ? "kube-system"
                                : binding.namespace(),
                        "uid",
                            call == ApiCall.READ_KUBE_SYSTEM_NAMESPACE
                                ? binding.expectedClusterIncarnationUid()
                                : binding.expectedNamespaceUid()),
                    "status",
                    Map.of("phase", "Active")));
        case READ_JWKS_CONFIG_MAP -> configMapResponse();
        case PATCH_JWKS_CONFIG_MAP -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          beforePatch.run();
          var patch = JSON.readTree(body);
          assertThat(patch.path("metadata").path("uid").asText()).isEqualTo(CONFIG_MAP_UID);
          assertThat(patch.path("metadata").path("resourceVersion").asText()).isEqualTo(version);
          assertThat(patch.path("data").size()).isEqualTo(2);
          assertThat(patch.path("data").has("jwks.json")).isTrue();
          assertThat(patch.path("data").has("jwt-generation.json")).isTrue();
          Map<String, String> changed = new LinkedHashMap<>(data);
          for (String key : List.of("jwks.json", "jwt-generation.json")) {
            changed.put(key, patch.path("data").path(key).asText());
          }
          data = Map.copyOf(changed);
          version = Integer.toString(Integer.parseInt(version) + 1);
          patches++;
          projectPublishedData.run();
          afterPatch.run();
          if (losePatchReply.getAndSet(false)) {
            lostPatchReplies++;
            throw new AccountJwtJwksApiBinding.ApiTransportException();
          }
          yield configMapResponse();
        }
        default -> throw new IllegalStateException("Unexpected controlled API endpoint");
      };
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private ApiResponse configMapResponse() throws Exception {
    return response(
        200,
        Map.of(
            "apiVersion",
            "v1",
            "kind",
            "ConfigMap",
            "metadata",
            Map.of(
                "name",
                "jwt-jwks",
                "namespace",
                binding.namespace(),
                "uid",
                CONFIG_MAP_UID,
                "resourceVersion",
                version),
            "data",
            data));
  }

  private static ApiResponse response(int status, Map<String, ?> value) throws Exception {
    return new ApiResponse(status, JSON.writeValueAsBytes(value));
  }

  void clearHooks() {
    beforePatch = () -> {};
    afterPatch = () -> {};
  }

  @Override
  public void close() {}
}

