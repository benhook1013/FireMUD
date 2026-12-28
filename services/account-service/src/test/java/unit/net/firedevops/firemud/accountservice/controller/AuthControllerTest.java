package net.firedevops.firemud.accountservice.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.AuthenticationResult;
import net.firedevops.firemud.accountservice.dto.BootstrapCharacterDto;
import net.firedevops.firemud.accountservice.dto.BootstrapRealmDto;
import net.firedevops.firemud.accountservice.dto.BootstrapWorldDto;
import net.firedevops.firemud.accountservice.dto.CompletePasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.dto.EmailVerificationRequest;
import net.firedevops.firemud.accountservice.dto.LoginRequest;
import net.firedevops.firemud.accountservice.dto.PasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.PlayerBootstrapRequest;
import net.firedevops.firemud.accountservice.dto.PlayerBootstrapResult;
import net.firedevops.firemud.accountservice.repository.AccountPasswordResetOperationRepository.OperationConflictException;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.config.CommonSecurityServletAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.ObjectMapper;

@WebMvcTest(AuthController.class)
@Import({
  CommonSecurityAutoConfiguration.class,
  CommonSecurityServletAutoConfiguration.class,
  AccountPlayerSignInLimits.class
})
class AuthControllerTest {

  @Autowired private MockMvc mockMvc;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @MockitoBean private AccountService accountService;

  @Test
  void localJoinResponseCarriesAccountUuidWithoutPublishingTheRoute() throws Exception {
    String accountUuid = "d09f80cb-a46a-415e-8d35-c9e8068e49de";
    var request =
        new net.firedevops.firemud.accountservice.dto.JoinPublicProductionRequest(
            "scope", "request");
    when(accountService.joinPublicProduction("bootstrap", request))
        .thenReturn(
            new net.firedevops.firemud.accountservice.dto.JoinPublicProductionResult(
                true,
                "JOINED",
                accountUuid,
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                8L,
                2L,
                1L,
                true,
                false));
    mockMvc
        .perform(
            post("/auth/bootstrap/join")
                .header(HttpHeaders.AUTHORIZATION, "Bearer bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.accountId").value(accountUuid))
        .andExpect(jsonPath("$.data.gameplayAdmissionAllowed").value(true));
  }

  @Test
  void successfulActiveMembershipResponsePreservesNonAdmittingSnapshot() throws Exception {
    String account = "d09f80cb-a46a-415e-8d35-c9e8068e49de";
    var request =
        new net.firedevops.firemud.accountservice.dto.JoinPublicProductionRequest(
            "scope", "active-request");
    when(accountService.joinPublicProduction("bootstrap", request))
        .thenReturn(
            new net.firedevops.firemud.accountservice.dto.JoinPublicProductionResult(
                true,
                "ALREADY_ACTIVE",
                account,
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                8L,
                3L,
                2L,
                false,
                false));
    mockMvc
        .perform(
            post("/auth/bootstrap/join")
                .header(HttpHeaders.AUTHORIZATION, "Bearer bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.success").value(true))
        .andExpect(jsonPath("$.data.outcomeCode").value("ALREADY_ACTIVE"))
        .andExpect(jsonPath("$.data.gameplayAdmissionAllowed").value(false));
  }

  @Test
  void publicOpenApiOmitsUnavailableBootstrapJoin() throws Exception {
    try (var input = getClass().getResourceAsStream("/openapi.yaml")) {
      Map<String, Object> document = new Yaml().load(input);
      Map<String, Object> paths = (Map<String, Object>) document.get("paths");
      Map<String, Object> components = (Map<String, Object>) document.get("components");
      Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
      Map<String, Object> playerBootstrapResult =
          (Map<String, Object>) schemas.get("PlayerBootstrapResult");
      Map<String, Object> playerBootstrapProperties =
          (Map<String, Object>) playerBootstrapResult.get("properties");
      Map<String, Object> playerBootstrapAccountId =
          (Map<String, Object>) playerBootstrapProperties.get("accountId");

      assertFalse(paths.containsKey("/auth/bootstrap/join"));
      assertTrue(((Map<String, Object>) paths.get("/auth/player-bootstrap")).containsKey("post"));
      assertTrue(((Map<String, Object>) paths.get("/auth/connect-token")).containsKey("post"));
      assertEquals("string", playerBootstrapAccountId.get("type"));
      assertEquals("uuid", playerBootstrapAccountId.get("format"));
      assertFalse(schemas.containsKey("JoinPublicProductionRequest"));
      assertFalse(schemas.containsKey("JoinPublicProductionResult"));
    }
  }

  @Test
  void publicOpenApiDocumentsRetryableCharacterDiscoveryOutage() throws Exception {
    try (var input = getClass().getResourceAsStream("/openapi.yaml")) {
      Map<String, Object> document = new Yaml().load(input);
      Map<String, Object> paths = (Map<String, Object>) document.get("paths");
      Map<String, Object> characterPath =
          (Map<String, Object>)
              paths.get("/auth/bootstrap/worlds/{worldSlug}/realms/{realmSlug}/characters");
      Map<String, Object> operation = (Map<String, Object>) characterPath.get("get");
      Map<String, Object> responses = (Map<String, Object>) operation.get("responses");
      Map<String, Object> outage = (Map<String, Object>) responses.get("503");

      assertEquals("#/components/responses/RetryableAuthenticationUnavailable", outage.get("$ref"));
    }
  }

  @Test
  void loginReturnsTokenAndAccountId() throws Exception {
    LoginRequest request = new LoginRequest("demo", "password");
    when(accountService.authenticate("demo", "password"))
        .thenReturn(new AuthenticationResult("4cae05e8-7a6b-4b14-9d44-665e3eec450b", "tok123"));

    mockMvc
        .perform(
            post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data.accountId").value("4cae05e8-7a6b-4b14-9d44-665e3eec450b"))
        .andExpect(jsonPath("$.data.authToken").value("tok123"));
  }

  @Test
  void loginAcceptsExistingOneCharacterPassword() throws Exception {
    LoginRequest request = new LoginRequest("demo", "x");
    when(accountService.authenticate("demo", "x"))
        .thenReturn(new AuthenticationResult("4cae05e8-7a6b-4b14-9d44-665e3eec450b", "tok123"));

    mockMvc
        .perform(
            post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data.authToken").value("tok123"));
  }

  @Test
  void bootstrapDiagnosticsOmitTheCredentialAndToken() {
    var request = new PlayerBootstrapRequest("demo", "test-secret");
    var result =
        new PlayerBootstrapResult(
            "4cae05e8-7a6b-4b14-9d44-665e3eec450b", "test-token",
            "2026-03-30T00:00:00Z", "2026-03-30T00:05:00Z");
    assertFalse(request.toString().contains(request.secret()));
    assertFalse(result.toString().contains(result.bootstrapToken()));
  }

  @Test
  void playerBootstrapReturnsShortLivedToken() throws Exception {
    PlayerBootstrapRequest request = new PlayerBootstrapRequest("demo", "password");
    when(accountService.issuePlayerBootstrap("demo", "password"))
        .thenReturn(
            new PlayerBootstrapResult(
                "4cae05e8-7a6b-4b14-9d44-665e3eec450b",
                "boot123",
                "2026-03-30T00:00:00Z",
                "2026-03-30T00:05:00Z"));

    mockMvc
        .perform(
            post("/auth/player-bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data.accountId").value("4cae05e8-7a6b-4b14-9d44-665e3eec450b"))
        .andExpect(jsonPath("$.data.bootstrapToken").value("boot123"));
  }

  @ParameterizedTest
  @CsvSource({
    "AUTH_INVALID_CREDENTIALS, 401",
    "AUTH_RETRY_LATER, 429",
    "AUTH_ABUSE_CONTROL_UNAVAILABLE, 503"
  })
  void refusedSignInsKeepTheirCodeAndStatus(String code, int status) throws Exception {
    var denial = new AuthenticationException(code, "Denied");
    when(accountService.issuePlayerBootstrap("demo", "password")).thenThrow(denial);
    when(accountService.authenticate("demo", "password")).thenThrow(denial);

    for (var signIn :
        Map.of(
                "/auth/player-bootstrap",
                new PlayerBootstrapRequest("demo", "password"),
                "/auth/login",
                new LoginRequest("demo", "password"))
            .entrySet()) {
      mockMvc
          .perform(
              post(signIn.getKey())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(signIn.getValue())))
          .andExpect(status().is(status))
          .andExpect(jsonPath("$.error.code").value(code));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void webSignInPostgresLockTimeoutIsRetryable(boolean translated) throws Exception {
    var cause = new SQLException("fixture lock timeout", "55P03");
    RuntimeException failure =
        translated
            ? new org.springframework.dao.CannotAcquireLockException("fixture", cause)
            : new org.jooq.exception.DataAccessException("fixture", cause);
    when(accountService.issuePlayerBootstrap("demo", "password")).thenThrow(failure);
    when(accountService.authenticate("demo", "password")).thenThrow(failure);
    for (var signIn :
        Map.of(
                "/auth/player-bootstrap",
                new PlayerBootstrapRequest("demo", "password"),
                "/auth/login",
                new LoginRequest("demo", "password"))
            .entrySet()) {
      mockMvc
          .perform(
              post(signIn.getKey())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(signIn.getValue())))
          .andExpect(status().isTooManyRequests())
          .andExpect(jsonPath("$.error.code").value("AUTH_RETRY_LATER"))
          .andExpect(content().string(not(containsString("fixture lock timeout"))));
    }
  }

  @Test
  void webSignInDoesNotClassifyOtherSqlFailuresAsLockContention() {
    var failure =
        new org.jooq.exception.DataAccessException("fixture", new SQLException("fixture", "08006"));
    when(accountService.authenticate("demo", "password")).thenThrow(failure);
    var controller =
        new AuthController(accountService, AccountPlayerSignInLimits.concurrencyOnly());
    assertSame(
        failure,
        assertThrows(
            org.jooq.exception.DataAccessException.class,
            () -> controller.login(new LoginRequest("demo", "password"))));
  }

  @Test
  void connectTokenSetsCookieAndReturnsMetadataOnly() throws Exception {
    ConnectTokenRequest request = new ConnectTokenRequest("scope-1", "req-7");
    when(accountService.issueConnectToken("boot123", new ConnectTokenRequest("scope-1", "req-7")))
        .thenReturn(
            new ConnectTokenResult(
                UUID.fromString("4cae05e8-7a6b-4b14-9d44-665e3eec450b"),
                UUID.fromString("5dbf16f9-8b7c-4c25-8e55-776f4ffd561c"),
                UUID.fromString("6ec027fa-9c8d-4d36-9f66-88705a0e672d"),
                "production",
                "scope-1",
                "conn123",
                "req-7",
                "2026-03-30T00:00:00Z",
                "2026-03-30T00:00:30Z",
                false));

    mockMvc
        .perform(
            post("/auth/connect-token")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data.connectToken").doesNotHaveJsonPath())
        .andExpect(content().string(not(containsString("conn123"))))
        .andExpect(jsonPath("$.data.accountId").value("4cae05e8-7a6b-4b14-9d44-665e3eec450b"))
        .andExpect(jsonPath("$.data.tenantId").value("5dbf16f9-8b7c-4c25-8e55-776f4ffd561c"))
        .andExpect(jsonPath("$.data.gameInstanceId").value("6ec027fa-9c8d-4d36-9f66-88705a0e672d"))
        .andExpect(jsonPath("$.data.realmSlug").value("production"))
        .andExpect(jsonPath("$.data.connectScopeId").value("scope-1"))
        .andExpect(jsonPath("$.data.jti").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.data.requestId").value("req-7"))
        .andExpect(jsonPath("$.data.issuedAt").value("2026-03-30T00:00:00Z"))
        .andExpect(jsonPath("$.data.expiresAt").value("2026-03-30T00:00:30Z"))
        .andExpect(jsonPath("$.data.replayed").value(false))
        .andExpect(
            header()
                .string(HttpHeaders.SET_COOKIE, containsString("Firemud-Connect-Token=conn123")))
        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Secure")))
        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Strict")))
        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/ws/game")))
        .andExpect(
            header()
                .string(
                    HttpHeaders.SET_COOKIE, matchesPattern(".*(?:^|;\\s*)Max-Age=30(?:;|$).*")));
  }

  @Test
  void listBootstrapWorldsReturnsVisibleWorlds() throws Exception {
    when(accountService.listBootstrapWorlds("boot123"))
        .thenReturn(List.of(new BootstrapWorldDto("tenant-demo", "demo", "Demo World")));

    mockMvc
        .perform(get("/auth/bootstrap/worlds").header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data[0].tenantSlug").value("tenant-demo"))
        .andExpect(jsonPath("$.data[0].worldSlug").value("demo"));
  }

  @Test
  void listBootstrapRealmsReturnsVisibleRealms() throws Exception {
    when(accountService.listBootstrapRealms("boot123", "tenant-demo", "demo"))
        .thenReturn(
            List.of(
                new BootstrapRealmDto(
                    "demo",
                    "production",
                    UUID.fromString("4c4b57d8-e3a2-48fe-9977-e7df0fdce901"),
                    "Live Realm",
                    UUID.fromString("07aee9f3-a635-4b7f-aa66-86489320d7c3"),
                    UUID.fromString("3ddc3564-435b-479d-b14d-c91995e673cc"),
                    17L,
                    23L,
                    UUID.fromString("8b1a9953-c461-4f4c-9f6d-1f5c5c0d2d88"),
                    "PLAYABLE_STATE_SCOPE_SHARED",
                    "SHARED",
                    "PRESEEDED_ONLY",
                    "2026-03-30T00:00:00Z",
                    "2026-03-30T00:02:00Z",
                    "scope-1")));

    mockMvc
        .perform(
            get("/auth/bootstrap/worlds/demo/realms")
                .param("tenantSlug", "tenant-demo")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data[0].realmSlug").value("production"))
        .andExpect(jsonPath("$.data[0].realmId").value("4c4b57d8-e3a2-48fe-9977-e7df0fdce901"))
        .andExpect(jsonPath("$.data[0].tenantId").value("07aee9f3-a635-4b7f-aa66-86489320d7c3"))
        .andExpect(
            jsonPath("$.data[0].gameInstanceId").value("3ddc3564-435b-479d-b14d-c91995e673cc"))
        .andExpect(jsonPath("$.data[0].requiresCharacterSelection").doesNotExist())
        .andExpect(jsonPath("$.data[0].catalogRevision").value(23))
        .andExpect(
            jsonPath("$.data[0].playableStateNamespaceId")
                .value("8b1a9953-c461-4f4c-9f6d-1f5c5c0d2d88"))
        .andExpect(jsonPath("$.data[0].playableStateScope").value("PLAYABLE_STATE_SCOPE_SHARED"))
        .andExpect(jsonPath("$.data[0].stateScope").value("SHARED"))
        .andExpect(jsonPath("$.data[0].connectScopeId").value("scope-1"));
  }

  @Test
  void listBootstrapRealmsRequiresTenantSelector() throws Exception {
    mockMvc
        .perform(
            get("/auth/bootstrap/worlds/demo/realms")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isBadRequest());
    org.mockito.Mockito.verifyNoInteractions(accountService);
  }

  @Test
  void listBootstrapCharactersReturnsCharacters() throws Exception {
    when(accountService.listBootstrapCharacters("boot123", "demo", "production", "scope-1"))
        .thenReturn(
            List.of(
                new BootstrapCharacterDto(
                    "11111111-1111-4111-8111-111111111111",
                    "Mara",
                    12,
                    "SHARED",
                    "PRESEEDED_ONLY")));

    mockMvc
        .perform(
            get("/auth/bootstrap/worlds/demo/realms/production/characters")
                .param("connectScopeId", "scope-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"))
        .andExpect(jsonPath("$.data[0].characterId").value("11111111-1111-4111-8111-111111111111"))
        .andExpect(jsonPath("$.data[0].characterName").value("Mara"))
        .andExpect(jsonPath("$.data[0].level").value(12))
        .andExpect(jsonPath("$.data[0].stateScope").value("SHARED"))
        .andExpect(jsonPath("$.data[0].characterCreationPolicy").value("PRESEEDED_ONLY"));
  }

  @Test
  void connectTokenReportsUnavailableWithoutSettingCookie() throws Exception {
    ConnectTokenRequest request = new ConnectTokenRequest("scope-1", "req-unavailable");
    when(accountService.issueConnectToken(
            "boot123", new ConnectTokenRequest("scope-1", "req-unavailable")))
        .thenThrow(
            new AuthenticationException(
                "AUTH_UNAVAILABLE", "Canonical gameplay connect-token authority is unavailable"));

    mockMvc
        .perform(
            post("/auth/connect-token")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.status").value("ERROR"))
        .andExpect(jsonPath("$.error.code").value("AUTH_UNAVAILABLE"))
        .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
  }

  @Test
  void listBootstrapCharactersRejectsMissingConnectScopeIdBeforeDispatch() throws Exception {
    mockMvc
        .perform(
            get("/auth/bootstrap/worlds/demo/realms/production/characters")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(accountService);
  }

  @Test
  void listBootstrapCharactersReportsRetryableEntitlementOutage() throws Exception {
    when(accountService.listBootstrapCharacters("boot123", "demo", "production", "scope-1"))
        .thenThrow(new AuthenticationException("ENTITLEMENT_UNAVAILABLE", "Authority unavailable"));

    mockMvc
        .perform(
            get("/auth/bootstrap/worlds/demo/realms/production/characters")
                .param("connectScopeId", "scope-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer boot123"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.status").value("ERROR"))
        .andExpect(jsonPath("$.error.code").value("ENTITLEMENT_UNAVAILABLE"));
  }

  @Test
  void requestPasswordResetReturnsSuccess() throws Exception {
    PasswordResetRequest req = new PasswordResetRequest("demo@example.com");

    mockMvc
        .perform(
            post("/auth/request-password-reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"));
  }

  @Test
  void rejectedResetDoesNotDiscloseWhetherTheTokenWasIssuedOrUsed() throws Exception {
    var request = new CompletePasswordResetRequest("opaque", "new-password");
    doThrow(
            new IllegalArgumentException("Invalid token"),
            new IllegalArgumentException("Token expired"),
            new OperationConflictException("Different password"))
        .when(accountService)
        .completePublicPasswordReset(eq(request), any());
    for (int attempt = 0; attempt < 3; attempt++) {
      mockMvc
          .perform(
              post("/auth/complete-password-reset")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(request)))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"))
          .andExpect(jsonPath("$.error.message").value("Invalid token"));
    }
  }

  @Test
  void busyResetReturnsTheSameRetryAsBusySignIn() throws Exception {
    doThrow(new AuthenticationException("AUTH_RETRY_LATER", "Authentication must be retried later"))
        .when(accountService)
        .completePublicPasswordReset(any(), any());
    mockMvc
        .perform(
            post("/auth/complete-password-reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    objectMapper.writeValueAsString(
                        new CompletePasswordResetRequest("opaque", "new-password"))))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.error.code").value("AUTH_RETRY_LATER"));
  }

  @Test
  void completePasswordResetRetainsMinimumPasswordLength() throws Exception {
    CompletePasswordResetRequest request = new CompletePasswordResetRequest("tok", "12345");

    mockMvc
        .perform(
            post("/auth/complete-password-reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(accountService);
  }

  @Test
  void requestEmailVerificationReturnsSuccess() throws Exception {
    EmailVerificationRequest req = new EmailVerificationRequest("demo@example.com");

    mockMvc
        .perform(
            post("/auth/request-email-verification")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"));

    org.mockito.Mockito.verify(accountService).requestEmailVerification("demo@example.com");
  }

  @Test
  void requestEmailVerificationRejectsInvalidEmailBeforeDispatch() throws Exception {
    EmailVerificationRequest req = new EmailVerificationRequest("not-an-email");

    mockMvc
        .perform(
            post("/auth/request-email-verification")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

    verifyNoInteractions(accountService);
  }

  @Test
  void verifyEmailReturnsSuccess() throws Exception {
    net.firedevops.firemud.accountservice.dto.VerifyEmailRequest req =
        new net.firedevops.firemud.accountservice.dto.VerifyEmailRequest("tok");

    mockMvc
        .perform(
            post("/auth/verify-email")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUCCESS"));
  }

  @Test
  void emailedGetRequestsNeverConsumeTokens() throws Exception {
    for (String path :
        List.of("/auth/verify-email", "/auth/complete-password-reset", "/auth/reset-password")) {
      mockMvc.perform(get(path).param("token", "tok")).andExpect(status().is4xxClientError());
    }
    verifyNoInteractions(accountService);
  }
}
