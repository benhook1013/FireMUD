package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import net.firedevops.firemud.accountservice.service.session.AccountFirstWalkApplicationFixture.Player;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the {@code /play} page does for one player, as plain requests to Gateway's public port. The
 * page itself runs in a browser and has its own tests.
 */
final class OrdinaryFirstWalkBrowser implements AutoCloseable {
  static final String ORIGIN = "https://play.example.test";
  private static final String COOKIE = "Firemud-Connect-Token=";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final HttpClient client = HttpClient.newHttpClient();
  private final int port;

  /** Of the newest cookie; the page shows it with the cookie. */
  private String requestId;

  private final String token;
  private final String tenantSlug;
  private final String worldSlug;

  OrdinaryFirstWalkBrowser(int port, Player player, String password) throws Exception {
    this.port = port;
    token =
        data(
                request("/player-bootstrap"),
                body().put("accountIdentifier", player.email()).put("secret", password))
            .get("bootstrapToken")
            .textValue();
    var worlds = data(signedIn("/bootstrap/worlds"), null);
    assertThat(worlds).hasSize(1);
    tenantSlug = worlds.get(0).get("tenantSlug").textValue();
    worldSlug = worlds.get(0).get("worldSlug").textValue();
  }

  /** The world as the page tells the player to type it. */
  String world() {
    return tenantSlug + "/" + worldSlug;
  }

  void join() throws Exception {
    data(signedIn("/bootstrap/join"), onRealm());
  }

  /** The one-use cookie that Account sets for the next connection. */
  String connectCookie() throws Exception {
    var asked = onRealm();
    requestId = asked.get("requestId").textValue();
    var response = send(signedIn("/connect-token"), asked);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var cookie =
        response.headers().allValues("Set-Cookie").stream()
            .filter(value -> value.startsWith(COOKIE))
            .findFirst()
            .orElseThrow();
    assertThat(cookie).contains("Secure", "HttpOnly", "SameSite=Strict", "Path=/ws/game");
    var value = cookie.substring(0, cookie.indexOf(';'));
    assertThat(response.body()).doesNotContain(value.substring(COOKIE.length()));
    return value;
  }

  /** The page clears its cookie while Account waits out any outstanding issuance. */
  void logOut(String cookie) throws Exception {
    var logoutId = UUID.randomUUID().toString();
    boolean ended = logoutEnded(logoutId);
    assertThat(send(signedIn("/bootstrap/worlds"), null).statusCode()).isEqualTo(401);

    var revoke =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/ws/game/connect-token/revoke"))
            .timeout(Duration.ofSeconds(20))
            .header("Origin", ORIGIN)
            .header("Cookie", cookie)
            .header("X-CSRF-Token", requestId)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
    var revoked = client.send(revoke, HttpResponse.BodyHandlers.discarding());
    assertThat(revoked.statusCode()).isEqualTo(204);
    assertThat(revoked.headers().firstValue("Set-Cookie").orElseThrow())
        .contains(COOKIE + ";", "Max-Age=0", "Path=/ws/game");

    if (!ended) {
      await()
          .atMost(Duration.ofSeconds(45))
          .pollInterval(Duration.ofSeconds(2))
          .until(() -> logoutEnded(logoutId));
    }
  }

  private boolean logoutEnded(String logoutId) throws Exception {
    var response = send(signedIn("/logout").header("Idempotency-Key", logoutId), body());
    assertThat(response.statusCode()).isIn(200, 202);
    var result = JSON.readTree(response.body());
    assertThat(result.path("status").textValue()).isEqualTo("SUCCESS");
    var ended = result.path("data").path("ended");
    assertThat(ended.isBoolean()).isTrue();
    assertThat(ended.booleanValue()).isEqualTo(response.statusCode() == 200);
    return ended.booleanValue();
  }

  OrdinaryFirstWalkCluster.Connection open(String cookie) {
    return new OrdinaryFirstWalkCluster.Connection(
        HttpClient.newHttpClient(),
        URI.create("ws://localhost:" + port + "/ws/game"),
        List.of("Origin", ORIGIN, "Cookie", cookie),
        "firemud.play",
        requestId);
  }

  /** Gateway's reason for not opening a connection with this cookie. */
  String refusal(String cookie) {
    var refused = catchThrowable(() -> open(cookie).close());
    assertThat(refused)
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(WebSocketHandshakeException.class);
    return ((WebSocketHandshakeException) refused.getCause())
        .getResponse()
        .headers()
        .firstValue("X-Firemud-Handshake-Error-Class")
        .orElse("");
  }

  /** Scopes are short-lived, so every action starts from a fresh one, as on the page. */
  private ObjectNode onRealm() throws Exception {
    var realms =
        data(
            signedIn(
                "/bootstrap/worlds/"
                    + worldSlug
                    + "/realms?tenantSlug="
                    + URLEncoder.encode(tenantSlug, StandardCharsets.UTF_8)),
            null);
    assertThat(realms).hasSize(1);
    return body()
        .put("connectScopeId", realms.get(0).get("connectScopeId").textValue())
        .put("requestId", UUID.randomUUID().toString());
  }

  private static ObjectNode body() {
    return JsonNodeFactory.instance.objectNode();
  }

  private HttpRequest.Builder signedIn(String path) {
    return request(path).header("Authorization", "Bearer " + token);
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(
            URI.create("http://localhost:" + port + "/api/account/auth" + path))
        .timeout(Duration.ofSeconds(20))
        .header("Origin", ORIGIN);
  }

  private JsonNode data(HttpRequest.Builder request, ObjectNode body) throws Exception {
    var response = send(request, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JSON.readTree(response.body()).get("data");
  }

  private HttpResponse<String> send(HttpRequest.Builder request, ObjectNode body) throws Exception {
    if (body != null) {
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Override
  public void close() {
    client.shutdownNow();
  }
}
