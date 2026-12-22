package net.firedevops.firemud.entitymanagement.runtimecatalog;

import io.grpc.BindableService;
import java.util.List;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.runtimecatalog.FixedDemoCatalogObserver;
import net.firedevops.firemud.entitymanagement.config.PreseededActorAssignmentConfiguration;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityRuntimeFamilyCatalogRepository.CatalogConflictException;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs the installed catalog and immutable actor reads without starting Entity writers. */
public final class InstalledFixedDemoEntityObserver {
  private InstalledFixedDemoEntityObserver() {}

  public static void main(String[] args) throws Exception {
    FixedDemoCatalogObserver.serveEntity(InstalledFixedDemoEntityObserver::bind);
  }

  private static List<BindableService> bind(FixedDemoCatalogObserver.Installation installation) {
    var source =
        new DriverManagerDataSource(
            installation.jdbcUrl(), installation.login(), installation.readPassword());
    source.setSchema(installation.schema());
    var transactions = new DataSourceTransactionManager(source);
    var transactionalSource = new TransactionAwareDataSourceProxy(source);
    var sql = DSL.using(transactionalSource, SQLDialect.POSTGRES);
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
    // Complete the read-only owner setup before advertising the gRPC listener.
    observe(coverage, new Request(installation.catalogRequestId(), installation.namespace()));
    var catalogs =
        new EntityRuntimeFamilyCatalogReadGrpcService(
            request -> {
              if (!installation.catalogRequestId().equals(request.readRequestId())) {
                throw new CatalogConflictException(
                    "Installer-pinned Entity catalog request required");
              }
              var before = observe(coverage, request);
              var evidence = repository.read(request);
              if (!before.equals(observe(coverage, request))) {
                throw new CatalogConflictException("Installed Entity roster observation changed");
              }
              return evidence;
            },
            installation.namespace());
    var reads = new TransactionTemplate(transactions);
    reads.setReadOnly(true);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    var characters =
        new CharacterRepository(
            DSL.using(
                transactionalSource, SQLDialect.POSTGRES, new Settings().withRenderSchema(false)));
    var receipts = new PreseededActorAssignmentReceiptService(characters, reads);
    var actorReads =
        new PreseededActorAssignmentConfiguration()
            .bindRunOwnedPreseededActorReads(installation.namespace(), characters, receipts);
    return List.of(catalogs, actorReads);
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
