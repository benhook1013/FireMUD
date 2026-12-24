package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import net.firedevops.firemud.accountservice.service.session.AccountMountedJwtSignerBundle.InvalidMountedSignerBundleException;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Whether Account's ordinary signer is ACTIVE: promoted in Account's own records, and mounted here
 * as exactly that key. It enrolls, promotes and signs nothing.
 */
final class AccountFirstWalkSigner {
  private final AccountControlUiSignerOwner signers;
  private final TransactionTemplate transaction;

  AccountFirstWalkSigner(
      AccountControlUiSignerOwner signers, PlatformTransactionManager transactions) {
    this.signers = Objects.requireNonNull(signers);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
  }

  /** False before the first promotion; refuses a missing or different mounted key after it. */
  boolean active() {
    var committed =
        transaction.execute(
            ignored -> signers.hasCommitted() ? signers.captureCurrent() : null);
    if (committed == null) return false;
    try {
      signers.requireMounted(committed);
    } catch (InvalidMountedSignerBundleException invalid) {
      throw FirstWalkWorkload.refused("the mounted signing key is not Account's ACTIVE signer");
    }
    return true;
  }
}
