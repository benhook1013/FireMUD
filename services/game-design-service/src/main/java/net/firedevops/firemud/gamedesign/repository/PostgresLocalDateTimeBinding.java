package net.firedevops.firemud.gamedesign.repository;

import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import org.jooq.BindingGetResultSetContext;
import org.jooq.BindingSetStatementContext;
import org.jooq.Converter;
import org.jooq.Converters;
import org.jooq.DataType;
import org.jooq.impl.AbstractBinding;
import org.jooq.impl.SQLDataType;

/** JDBC 4.2 wall-time binding for PostgreSQL timestamp without time zone. */
final class PostgresLocalDateTimeBinding extends AbstractBinding<LocalDateTime, LocalDateTime> {
  private static final long serialVersionUID = 1L;

  static final DataType<LocalDateTime> DATA_TYPE =
      SQLDataType.LOCALDATETIME.asConvertedDataType(new PostgresLocalDateTimeBinding());

  @Override
  public Converter<LocalDateTime, LocalDateTime> converter() {
    return Converters.identity(LocalDateTime.class);
  }

  @Override
  public void set(BindingSetStatementContext<LocalDateTime> context) throws SQLException {
    // The default jOOQ LocalDateTime binding converts through java.sql.Timestamp,
    // losing a wall time in a JVM daylight-saving gap before the driver sees it.
    context.statement().setObject(context.index(), context.value(), Types.TIMESTAMP);
  }

  @Override
  public void get(BindingGetResultSetContext<LocalDateTime> context) throws SQLException {
    context.value(context.resultSet().getObject(context.index(), LocalDateTime.class));
  }
}
