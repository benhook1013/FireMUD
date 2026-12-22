package net.firedevops.firemud.automationscripting.runtimecatalog;

import io.grpc.BindableService;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.runtimecatalog.FixedDemoCatalogObserver;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/** Runs the fixed-demo Automation catalog observer as a dedicated process. */
public final class InstalledFixedDemoAutomationObserver {
  private InstalledFixedDemoAutomationObserver() {}

  public static void main(String[] args) throws Exception {
    FixedDemoCatalogObserver.serve(
        "automation-scripting-service", InstalledFixedDemoAutomationObserver::bind);
  }

  private static BindableService bind(FixedDemoCatalogObserver.Installation installation) {
    var dataSource =
        new DriverManagerDataSource(
            installation.jdbcUrl(), installation.login(), installation.readPassword());
    var transactions = new DataSourceTransactionManager(dataSource);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var coverage =
        new FixedDemoAutomationSqlCoverage(
            dsl,
            new FixedDemoAutomationSqlCoverage.Installation(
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
        new AutomationRuntimeFamilyCatalogRepository(
            dsl, transactions, installation.schema(), installation.namespace());

    return new AutomationRuntimeFamilyCatalogReadGrpcService(
        request -> {
          if (!installation.catalogRequestId().equals(request.readRequestId())) {
            throw new AutomationRuntimeFamilyCatalogRepository.CatalogConflictException(
                "Catalog request does not match the fixed-demo installation");
          }
          requireAbsence(coverage, request);
          var evidence = repository.read(request);
          requireAbsence(coverage, request);
          return evidence;
        },
        installation.namespace());
  }

  private static void requireAbsence(FixedDemoAutomationSqlCoverage coverage, Request request) {
    try {
      coverage.observe(request);
    } catch (IllegalStateException refused) {
      if (refused instanceof FixedDemoAutomationSqlCoverage.CoverageRefusal) {
        org.slf4j.LoggerFactory.getLogger(InstalledFixedDemoAutomationObserver.class)
            .warn("{}", refused.getMessage());
      }
      throw new AutomationRuntimeFamilyCatalogRepository.CatalogConflictException(
          "Fixed-demo Automation SQL coverage refused");
    }
  }
}
