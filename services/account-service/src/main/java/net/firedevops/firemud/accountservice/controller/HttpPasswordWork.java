package net.firedevops.firemud.accountservice.controller;

import java.sql.SQLException;
import java.util.function.Supplier;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;

/** Adapts transactional password-work contention only after the permit and transaction unwind. */
final class HttpPasswordWork {
  private HttpPasswordWork() {}

  static <T> T retryLockContention(Supplier<T> work) {
    try {
      return work.get();
    } catch (org.jooq.exception.DataAccessException
        | org.springframework.dao.DataAccessException failure) {
      boolean lockUnavailable =
          failure instanceof org.jooq.exception.DataAccessException jooq
              ? "55P03".equals(jooq.sqlState())
              : failure.getCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState());
      if (lockUnavailable) {
        throw new AuthenticationException(
            AuthenticationErrorCodes.RETRY_LATER, "Authentication must be retried later");
      }
      throw failure;
    }
  }
}
