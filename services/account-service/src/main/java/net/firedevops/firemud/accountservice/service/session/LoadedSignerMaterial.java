package net.firedevops.firemud.accountservice.service.session;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Objects;

/**
 * One mounted Account signer whose private key, public key and identity were checked against each
 * other. Holding it gives no permission to sign: only an ACTIVE signer owner may do that.
 */
public record LoadedSignerMaterial(
    AccountMountedJwtSignerBundle.ExpectedIdentity identity,
    PrivateKey privateKey,
    RSAPublicKey publicKey,
    Path privateRoot,
    Path publicRoot) {
  public LoadedSignerMaterial {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(privateKey, "privateKey");
    Objects.requireNonNull(publicKey, "publicKey");
    Objects.requireNonNull(privateRoot, "privateRoot");
    Objects.requireNonNull(publicRoot, "publicRoot");
  }

  /** Never prints key material. */
  @Override
  public String toString() {
    return "LoadedSignerMaterial[kid=" + identity.kid() + "]";
  }
}
