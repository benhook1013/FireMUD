package net.firedevops.firemud.accountservice.controller;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.UUID;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountBrowserLogout;
import net.firedevops.firemud.common.ApiResponse;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(
    name = {FirstWalkWorkload.ENABLED, "firemud.first-walk.browser.enabled"},
    havingValue = "true")
public class BrowserLogoutController {
  private final AccountBrowserLogout logout;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Spring supplies the shared logout handler.")
  public BrowserLogoutController(AccountBrowserLogout logout) {
    this.logout = logout;
  }

  @PostMapping("/auth/logout")
  public ResponseEntity<ApiResponse<Result>> logout(@RequestHeader HttpHeaders headers) {
    var tokens = headers.getOrEmpty(HttpHeaders.AUTHORIZATION);
    var requests = headers.getOrEmpty("Idempotency-Key");
    if (tokens.size() != 1 || !tokens.getFirst().regionMatches(true, 0, "Bearer ", 0, 7)) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Expected one bootstrap bearer");
    }
    if (requests.size() != 1) throw new IllegalArgumentException("Expected one logout request ID");
    UUID request;
    try {
      request = UUID.fromString(requests.getFirst());
      if (!request.toString().equals(requests.getFirst())) throw new IllegalArgumentException();
    } catch (IllegalArgumentException malformed) {
      throw new IllegalArgumentException("Invalid logout request ID");
    }
    var result = logout.logoutResult(tokens.getFirst().substring(7), request);
    return ResponseEntity.status(result.ended() ? HttpStatus.OK : HttpStatus.ACCEPTED)
        .cacheControl(CacheControl.noStore())
        .body(ApiResponse.success(new Result(result.ended(), result.expiredWithoutIntent())));
  }

  public record Result(boolean ended, boolean expiredWithoutIntent) {}
}
