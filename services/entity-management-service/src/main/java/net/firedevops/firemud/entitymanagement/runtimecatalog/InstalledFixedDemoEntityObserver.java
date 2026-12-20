package net.firedevops.firemud.entitymanagement.runtimecatalog;

import io.grpc.BindableService;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.runtimecatalog.FixedDemoCatalogObserver;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository.CatalogConflictException;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/** Dedicated fixed Demo catalog process; it never starts the Entity application. */
public final class InstalledFixedDemoEntityObserver {
  private InstalledFixedDemoEntityObserver() {}

  public static void main(String[] args) throws Exception {
    FixedDemoCatalogObserver.serve(
        "entity-management-service", InstalledFixedDemoEntityObserver::bind);
  }

  private static BindableService bind(FixedDemoCatalogObserver.Installation installation) {
    var source =
        new DriverManagerDataSource(
            installation.jdbcUrl(), installation.login(), installation.readPassword());
    var transactions = new DataSourceTransactionManager(source);
    var sql = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var coverage =
        new FixedDemoEntitySqlCoverage(
            sql,
            new FixedDemoEntitySqlCoverage.Installation(
                installation.namespace(),
                installation.database(),
                installation.databaseId(),
                installation.schema(),
                installation.schemaId(),
                installation.schemaOwnerId(),
                installation.login(),
                installation.loginId(),
                installation.relationIds()));
    var repository =
        new EntityRuntimeFamilyCatalogRepository(
            sql, transactions, installation.schema(), installation.namespace());
    return new EntityRuntimeFamilyCatalogReadGrpcService(
        request -> {
          if (!installation.catalogRequestId().equals(request.readRequestId())) {
            throw new CatalogConflictException("Installer-pinned Entity catalog request required");
          }
          var before = observe(coverage, request);
          var evidence = repository.read(request);
          if (!before.equals(observe(coverage, request))) {
            throw new CatalogConflictException("Installed Entity roster observation changed");
          }
          return evidence;
        },
        installation.namespace());
  }

  private static FixedDemoEntitySqlCoverage.Evidence observe(
      FixedDemoEntitySqlCoverage coverage, Request request) {
    try {
      return coverage.observe(request);
    } catch (IllegalStateException refused) {
      throw new CatalogConflictException("Installed Entity roster observation refused");
    }
  }
}
