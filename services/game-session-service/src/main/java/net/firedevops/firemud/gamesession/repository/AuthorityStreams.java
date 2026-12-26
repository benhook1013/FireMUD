package net.firedevops.firemud.gamesession.repository;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The four outbox keys of each locally served binding. Guarded by AdmittedSessions. */
final class AuthorityStreams {
  private static final String PREFIX = AccountAuthoritySourceEventV1Codec.EVENT_STREAM_PREFIX;
  private static final Logger LOG = LoggerFactory.getLogger(AuthorityStreams.class);
  private static final Pattern KIND = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
  private static final Pattern SEQUENCE = Pattern.compile("[1-9][0-9]{0,18}");
  private final Map<String, Set<Session>> byStream = new HashMap<>();
  private final Set<String> reported = new HashSet<>();

  private static List<String> keys(CanonicalGameplayBindingIdentity identity) {
    return List.of(
        PREFIX + "issuer/" + identity.issuerId(),
        PREFIX + "account/" + identity.accountId(),
        PREFIX + "tenant/" + identity.tenantId(),
        PREFIX + "membership/" + identity.accountId() + "/" + identity.tenantId());
  }

  void add(CanonicalGameplayBindingIdentity identity, Session session) {
    for (var key : keys(identity))
      byStream.computeIfAbsent(key, ignored -> new HashSet<>()).add(session);
  }

  void remove(CanonicalGameplayBindingIdentity identity, Session session) {
    for (var key : keys(identity)) {
      var members = byStream.get(key);
      members.remove(session);
      if (members.isEmpty()) byStream.remove(key);
    }
  }

  boolean isEmpty() {
    return byStream.isEmpty();
  }

  Iterable<Session> affected(WatchAuthorityChangesResponse notice, Iterable<Session> all) {
    var key = notice.getOutboxStreamKey();
    var parts =
        key.startsWith(PREFIX) ? key.substring(PREFIX.length()).split("/", -1) : new String[] {""};
    var kind = parts[0];
    if (notice.getKind() == WatchAuthorityChangesResponse.Kind.KIND_CHANGE
        && SEQUENCE.matcher(notice.getOutboxSequence()).matches()
        && valid(kind, parts)) {
      return byStream.getOrDefault(key, Set.of());
    }
    // Do not include the scope or arbitrary payload text in logs.
    String label = KIND.matcher(kind).matches() ? kind : "malformed";
    if (reported.add(label)) {
      LOG.warn("Unrecognized Account authority stream kind={}, checking all local sessions", label);
    }
    return all;
  }

  private static boolean valid(String kind, String[] parts) {
    return switch (kind) {
      case "issuer" ->
          parts.length == 2 && GameSessionAccountDelegationProfile.ISSUER.equals(parts[1]);
      case "account", "tenant" -> parts.length == 2 && canonicalId(parts[1]);
      case "membership" -> parts.length == 3 && canonicalId(parts[1]) && canonicalId(parts[2]);
      default -> false;
    };
  }

  private static boolean canonicalId(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equals(text)
          && (id.getMostSignificantBits() != 0 || id.getLeastSignificantBits() != 0);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }
}
