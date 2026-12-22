package net.firedevops.firemud.socialgroups.runtimecatalog;

import io.grpc.BindableService;
import net.firedevops.firemud.common.runtimecatalog.FixedDemoCatalogObserver;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogRepository.CatalogConflictException;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/** Dedicated fixed Demo catalog process for an installer-held Social store. */
public final class InstalledFixedDemoSocialObserver {
  private InstalledFixedDemoSocialObserver() {}

  public static void main(String[] args) throws Exception {
    FixedDemoCatalogObserver.serve("social-groups-service", InstalledFixedDemoSocialObserver::bind);
  }

  private static BindableService bind(FixedDemoCatalogObserver.Installation installation) {
    var source =
        new DriverManagerDataSource(
            installation.jdbcUrl(), installation.login(), installation.readPassword());
    var transactions = new DataSourceTransactionManager(source);
    var sql = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var coverage =
        new FixedDemoSocialSqlCoverage(
            sql,
            new FixedDemoSocialSqlCoverage.Installation(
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
        new SocialRuntimeFamilyCatalogRepository(
            sql, transactions, installation.schema(), installation.namespace());
    return new SocialRuntimeFamilyCatalogReadGrpcService(
        request -> {
          if (!installation.catalogRequestId().equals(request.readRequestId())) {
            throw new CatalogConflictException("Installer-pinned Social catalog request required");
          }
          requireEmpty(coverage, request);
          var evidence = repository.read(request);
          requireEmpty(coverage, request);
          return evidence;
        },
        installation.namespace());
  }

  private static void requireEmpty(FixedDemoSocialSqlCoverage coverage, Request request) {
    try {
      coverage.observe(request);
    } catch (IllegalStateException refused) {
      if (refused instanceof FixedDemoSocialSqlCoverage.CoverageRefusal) {
        org.slf4j.LoggerFactory.getLogger(InstalledFixedDemoSocialObserver.class)
            .warn("{}", refused.getMessage());
      }
      throw new CatalogConflictException("Installed Social roster observation refused");
    }
  }
}
