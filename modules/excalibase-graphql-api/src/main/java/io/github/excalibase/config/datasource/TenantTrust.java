package io.github.excalibase.config.datasource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

/** Trust in exactly a record's CA: a server is accepted only when its certificate chains to it, never the JVM store. */
public final class TenantTrust {

  private static final String FIELD = "sslrootcert";

  private TenantTrust() {}

  /** @throws TenantTlsException the CA is not a PEM X.509 certificate */
  public static SSLContext sslContext(String caPem) {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trustManager(caPem)}, null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new TenantTlsException(FIELD + " cannot be made into a TLS context", e);
    }
  }

  static X509TrustManager trustManager(String caPem) {
    try {
      KeyStore authorities = KeyStore.getInstance(KeyStore.getDefaultType());
      authorities.load(null, null);
      int index = 0;
      for (X509Certificate authority : TenantTlsFiles.parseCertificates(caPem, FIELD)) {
        authorities.setCertificateEntry("ca-" + index, authority);
        index++;
      }
      TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(authorities);
      for (TrustManager manager : trust.getTrustManagers()) {
        if (manager instanceof X509TrustManager x509) {
          return x509;
        }
      }
      throw new TenantTlsException(FIELD + " gave no X.509 trust manager");
    } catch (GeneralSecurityException | IOException e) {
      throw new TenantTlsException(FIELD + " cannot be made into a trust store", e);
    }
  }
}
