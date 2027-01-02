package net.firedevops.firemud.gamesession.repository;

import org.jooq.exception.DataAccessException;

/** The provider acquired a regional read loan but could not confirm its return. */
public final class RegionalReadReturnUnproven extends DataAccessException {
  private static final long serialVersionUID = 1L;

  public RegionalReadReturnUnproven(Throwable cause) {
    super("Regional read connection return could not be confirmed", cause);
  }
}
