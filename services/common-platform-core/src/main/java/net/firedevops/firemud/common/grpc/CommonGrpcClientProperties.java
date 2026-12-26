package net.firedevops.firemud.common.grpc;

import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Shared TLS configuration for outbound gRPC connections. */
@Data
@ConfigurationProperties(prefix = "firemud.grpc")
public class CommonGrpcClientProperties {
  private String certChain;
  private String privateKey;
  private String caCert;
  private boolean plaintext;

  /**
   * Presented instead of the certificate and key files, which a channel reads only once, when it is
   * built. Set in code, never bound from configuration.
   */
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @EqualsAndHashCode.Exclude
  private KeyManagerFactory keys;

  /** These settings for channels that outlive their certificate and so ask {@code keys} for it. */
  public CommonGrpcClientProperties presenting(KeyManagerFactory keys) {
    var presenting = copy();
    presenting.keys = Objects.requireNonNull(keys, "keys");
    return presenting;
  }

  public CommonGrpcClientProperties copy() {
    CommonGrpcClientProperties copy = new CommonGrpcClientProperties();
    copy.setCertChain(certChain);
    copy.setPrivateKey(privateKey);
    copy.setCaCert(caCert);
    copy.setPlaintext(plaintext);
    copy.keys = keys;
    return copy;
  }
}
