package io.github.excalibase.config.datasource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A document tenant trusts exactly its record's CA: another CA's server, or one the JVM store trusts, is refused. */
class TenantTrustTest {

    private static final String AUTH_TYPE = "ECDHE_ECDSA";
    private static TestPki pki;
    private static TestPki otherPki;

    @BeforeAll
    static void generate(@TempDir Path pkiDir, @TempDir Path otherDir) throws Exception {
        pki = TestPki.generate(pkiDir, "engine");
        otherPki = TestPki.generate(otherDir, "engine");
    }

    private static X509Certificate[] chain(String pem) {
        return TenantTlsFiles.parseCertificates(pem, "server").toArray(X509Certificate[]::new);
    }

    @Test
    void aServerOfTheRecordsCa_isTrusted() {
        X509TrustManager trust = TenantTrust.trustManager(pki.caCertificate);
        X509Certificate[] server = chain(pki.serverCertificate);

        assertThatCode(() -> trust.checkServerTrusted(server, AUTH_TYPE)).doesNotThrowAnyException();
        assertThat(trust.getAcceptedIssuers()).hasSize(1);
    }

    @Test
    void aServerOfAnotherCa_isRefused() {
        X509TrustManager trust = TenantTrust.trustManager(pki.caCertificate);
        X509Certificate[] stranger = chain(otherPki.serverCertificate);

        assertThatThrownBy(() -> trust.checkServerTrusted(stranger, AUTH_TYPE)).isInstanceOf(CertificateException.class);
    }

    @Test
    void aContext_isBuiltFromTheCa_andGarbageIsRefused() {
        SSLContext context = TenantTrust.sslContext(pki.caCertificate);

        assertThat(context.getProtocol()).isEqualTo("TLS");
        assertThatThrownBy(() -> TenantTrust.sslContext("not a certificate")).isInstanceOf(TenantTlsException.class);
    }
}
