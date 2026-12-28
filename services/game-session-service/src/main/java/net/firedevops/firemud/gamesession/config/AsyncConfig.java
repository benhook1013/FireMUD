package net.firedevops.firemud.gamesession.config;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Provides bounded executors for background Game Session work. */
@Configuration
@EnableAsync
public class AsyncConfig {
  @Bean(name = "tickExecutor")
  public Executor tickExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    int cores = Runtime.getRuntime().availableProcessors();
    executor.setCorePoolSize(cores);
    executor.setMaxPoolSize(cores * 2);
    executor.setQueueCapacity(100);
    executor.setThreadNamePrefix("tick-");
    executor.initialize();
    return executor;
  }

  @Bean(name = "scriptEventExecutor")
  public Executor scriptEventExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(4);
    executor.setQueueCapacity(200);
    executor.setThreadNamePrefix("script-event-");
    executor.initialize();
    return executor;
  }

  @Bean(name = "gameplayCommandRecoveryExecutor")
  public Executor gameplayCommandRecoveryExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(1);
    executor.setMaxPoolSize(1);
    executor.setQueueCapacity(1);
    executor.setThreadNamePrefix("gameplay-command-recovery-");
    executor.initialize();
    return executor;
  }

  @Bean(name = "commandHistoryRetentionScheduler")
  public ThreadPoolTaskScheduler commandHistoryRetentionScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("command-history-retention-");
    scheduler.initialize();
    return scheduler;
  }

  // The explicitly routed admission trigger must not change the default
  // scheduler selection for unrelated, unqualified scheduled methods.
  @Bean(name = "admittedSessionRecheckScheduler", defaultCandidate = false)
  public ThreadPoolTaskScheduler admittedSessionRecheckScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("admitted-session-trigger-");
    // Spring owns initialization and shutdown of this dedicated scheduler.
    return scheduler;
  }

  @Bean(name = "queueLockRenewalExecutor", destroyMethod = "shutdown")
  public ScheduledExecutorService queueLockRenewalExecutor() {
    return Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "queue-lock-renewal");
      thread.setDaemon(true);
      return thread;
    });
  }
}
