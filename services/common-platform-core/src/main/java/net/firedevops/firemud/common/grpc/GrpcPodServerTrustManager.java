package net.firedevops.firemud.common.grpc;

import java.net.Socket;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Objects;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/** Adds exact workload URI and Pod public-key checks to normal TLS server verification. */
public final class GrpcPodServerTrustManager extends X509ExtendedTrustManager {
  private final X509ExtendedTrustManager delegate;
  private final String uri;
  private final String podSpki;

  public GrpcPodServerTrustManager(X509ExtendedTrustManager delegate, String uri, String podSpki) {
    this.delegate = Objects.requireNonNull(delegate);
    this.uri =
        GrpcPeerIdentity.parseUri(uri)
            .filter(peer -> peer.uri().equals(uri))
            .orElseThrow(() -> new IllegalArgumentException("Exact workload URI is required"))
            .uri();
    if (podSpki == null || !podSpki.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Exact Pod SPKI SHA-256 is required");
    }
    this.podSpki = podSpki;
  }

  private void requirePod(X509Certificate[] chain) throws CertificateException {
    if (chain == null
        || chain.length == 0
        || GrpcPeerIdentity.fromCertificate(chain[0])
            .filter(peer -> uri.equals(peer.uri()))
            .isEmpty()) {
      throw new CertificateException("TLS peer lacks the exact workload identity");
    }
    try {
      byte[] spki = chain[0].getPublicKey().getEncoded();
      if (spki == null
          || !podSpki.equals(
              HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki)))) {
        throw new CertificateException("TLS peer lacks the exact Pod key");
      }
    } catch (NoSuchAlgorithmException | RuntimeException unavailable) {
      throw new CertificateException("TLS Pod key could not be verified", unavailable);
    }
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine)
      throws CertificateException {
    delegate.checkServerTrusted(chain, type, engine);
    requirePod(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket)
      throws CertificateException {
    delegate.checkServerTrusted(chain, type, socket);
    requirePod(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
    delegate.checkServerTrusted(chain, type);
    requirePod(chain);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine)
      throws CertificateException {
    delegate.checkClientTrusted(chain, type, engine);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket)
      throws CertificateException {
    delegate.checkClientTrusted(chain, type, socket);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
    delegate.checkClientTrusted(chain, type);
  }

  @Override
  public X509Certificate[] getAcceptedIssuers() {
    return delegate.getAcceptedIssuers();
  }
}
