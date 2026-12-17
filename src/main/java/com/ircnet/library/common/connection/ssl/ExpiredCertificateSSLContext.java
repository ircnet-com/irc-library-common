package com.ircnet.library.common.connection.ssl;

import javax.net.ssl.CertPathTrustManagerParameters;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathChecker;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;

public final class ExpiredCertificateSSLContext {
    private ExpiredCertificateSSLContext() {
    }

    public static SSLContext create() throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
        factory.init((KeyStore) null);
        X509ExtendedTrustManager strict = extendedTrustManager(factory);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new ExpiredLeafTrustManager(strict)}, null);
        return context;
    }

    private static X509ExtendedTrustManager extendedTrustManager(TrustManagerFactory factory)
            throws GeneralSecurityException {
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager extended) {
                return extended;
            }
        }
        throw new GeneralSecurityException("No connection-aware PKIX trust manager available");
    }

    private static final class ExpiredLeafTrustManager extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager strict;

        private ExpiredLeafTrustManager(X509ExtendedTrustManager strict) {
            this.strict = strict;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            boolean verifyHost = engine != null && "HTTPS".equalsIgnoreCase(
                    engine.getSSLParameters().getEndpointIdentificationAlgorithm());
            checkServer(chain, verifyHost ? engine.getHandshakeSession() : null,
                    manager -> manager.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            SSLSession session = null;
            if (socket instanceof SSLSocket sslSocket && "HTTPS".equalsIgnoreCase(
                    sslSocket.getSSLParameters().getEndpointIdentificationAlgorithm())) {
                session = sslSocket.getHandshakeSession();
            }
            checkServer(chain, session, manager -> manager.checkServerTrusted(chain, authType, socket));
        }

        // The exception is not available without connection/hostname information.
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            strict.checkServerTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            strict.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            strict.checkClientTrusted(chain, authType, socket);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            strict.checkClientTrusted(chain, authType, engine);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return strict.getAcceptedIssuers();
        }

        private void checkServer(X509Certificate[] chain, SSLSession session, TrustCheck check)
                throws CertificateException {
            try {
                check.validate(strict);
                return;
            } catch (CertificateException failure) {
                Date now = new Date();
                if (chain == null || chain.length == 0 || chain[0] == null
                        || !chain[0].getNotAfter().before(now)
                        || !isLeafExpiry(failure, chain[0]) || !canUseHistoricalDate(session)) {
                    throw failure;
                }
                try {
                    // Validate using the same SSLEngine or socket, including endpoint identification.
                    check.validate(createHistoricalManager(chain[0], now));
                } catch (GeneralSecurityException rejection) {
                    CertificateException error = new CertificateException(
                            "Expired server certificate exception rejected: " + rejection.getMessage(), rejection);
                    error.addSuppressed(failure);
                    throw error;
                }
            }
        }

        private X509ExtendedTrustManager createHistoricalManager(X509Certificate leaf, Date now)
                throws GeneralSecurityException {
            Date historical = new Date(leaf.getNotAfter().getTime() - 1);
            leaf.checkValidity(historical);

            Set<TrustAnchor> anchors = new HashSet<>();
            for (X509Certificate certificate : strict.getAcceptedIssuers()) {
                // Only current, configured CA trust anchors may authorize the exception.
                if (certificate.getBasicConstraints() < 0) {
                    continue;
                }
                try {
                    certificate.checkValidity(now);
                    certificate.checkValidity(historical);
                    anchors.add(new TrustAnchor(certificate, null));
                } catch (CertificateException ignored) {
                    // A CA outside its validity period cannot authorize the exception.
                }
            }
            X509CertSelector target = new X509CertSelector();
            target.setCertificate(leaf);
            PKIXBuilderParameters parameters = new PKIXBuilderParameters(anchors, target);
            parameters.setDate(historical);
            // Historical validation is not used if revocation checking is configured.
            parameters.setRevocationEnabled(false);
            parameters.addCertPathChecker(new CurrentIssuerValidityChecker(leaf, now));
            TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
            factory.init(new CertPathTrustManagerParameters(parameters));
            return extendedTrustManager(factory);
        }
    }

    private static boolean isLeafExpiry(CertificateException error, X509Certificate leaf) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertPathValidatorException validation
                    && validation.getReason() == CertPathValidatorException.BasicReason.EXPIRED
                    && validation.getIndex() == 0 && validation.getCertPath() != null
                    && !validation.getCertPath().getCertificates().isEmpty()
                    && leaf.equals(validation.getCertPath().getCertificates().get(0))) {
                return true;
            }
        }
        return false;
    }

    private static boolean canUseHistoricalDate(SSLSession session) {
        // Never reinterpret revocation or stapled OCSP status at an older date.
        return session instanceof ExtendedSSLSession extended
                && extended.getStatusResponses().isEmpty()
                && !Boolean.getBoolean("com.sun.net.ssl.checkRevocation")
                && !Boolean.getBoolean("com.sun.security.enableCRLDP")
                && !Boolean.parseBoolean(Security.getProperty("ocsp.enable"));
    }

    @FunctionalInterface
    private interface TrustCheck {
        void validate(X509ExtendedTrustManager manager) throws CertificateException;
    }

    /** Require all non-leaf certificates in the actual selected path to be currently valid. */
    private static final class CurrentIssuerValidityChecker extends PKIXCertPathChecker {
        private final X509Certificate leaf;
        private final Date now;

        private CurrentIssuerValidityChecker(X509Certificate leaf, Date now) {
            this.leaf = leaf;
            this.now = new Date(now.getTime());
        }

        @Override
        public void init(boolean forward) {
        }

        @Override
        public boolean isForwardCheckingSupported() {
            return true;
        }

        @Override
        public Set<String> getSupportedExtensions() {
            return Set.of();
        }

        @Override
        public void check(Certificate certificate, Collection<String> unresolvedCritExts)
                throws CertPathValidatorException {
            if (!leaf.equals(certificate)) {
                try {
                    ((X509Certificate) certificate).checkValidity(now);
                } catch (CertificateException e) {
                    throw new CertPathValidatorException("A CA certificate is not currently valid", e);
                }
            }
        }
    }
}
