package net.firedevops.firemud.accountservice.service.session;

import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding.Binding;

/** Protected environment identity a signer-readiness delivery must still belong to. */
public interface AccountSignerReadinessScope {
  /** Refuses when the protected bindings no longer name this exact environment. */
  void requireCurrent();

  /** Refuses a readiness-harness binding that belongs to another environment. */
  void requireHarnessBinding(Binding harness);
}
