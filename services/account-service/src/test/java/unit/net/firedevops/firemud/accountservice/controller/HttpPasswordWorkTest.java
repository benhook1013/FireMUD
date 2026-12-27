package net.firedevops.firemud.accountservice.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpPasswordWorkTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlyPostgresLockContentionIsRetryable(boolean translated) {
    var sql = new SQLException("fixture lock timeout", "55P03");
    RuntimeException failure =
        translated
            ? new org.springframework.dao.CannotAcquireLockException("fixture", sql)
            : new org.jooq.exception.DataAccessException("fixture", sql);
    var refusal =
        assertThrows(
            AuthenticationException.class,
            () ->
                HttpPasswordWork.retryLockContention(() -> {
                  throw failure;
                }));
    assertEquals(AuthenticationErrorCodes.RETRY_LATER, refusal.getCode());
    assertEquals("Authentication must be retried later", refusal.getMessage());
  }

  @Test
  void anotherDatabaseFailureKeepsItsOriginalIdentity() {
    var failure =
        new org.jooq.exception.DataAccessException("fixture", new SQLException("fixture", "08006"));
    assertSame(
        failure,
        assertThrows(
            org.jooq.exception.DataAccessException.class,
            () ->
                HttpPasswordWork.retryLockContention(() -> {
                  throw failure;
                })));
  }
}
