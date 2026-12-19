package it.akai.customremote;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Host-side regression suite for the P0 TLS/RTC defect in TlsCertificateManager:
 * 1. Renewal of an expired server leaf cert (exact AKAI TV 2020-2021 bug) preserving the original Root CA.
 * 2. Untrustworthy / pre-NTP clock rejection (floor, firmware build time, high-water-mark, NTP drift, UTCTime bound).
 * 3. Reboot persistence, idempotence, and pre-NTP cold boot -> post-NTP recovery.
 * 4. Invalid / mismatched / expired Root CA and ca_key.der verification (fail-closed).
 * 5. Save interruption before atomic swap, ROOT_CA_MISMATCH, broken leaf chain, and .bak self-healing.
 *
 * Uses strictly synthetic RSA keys inside an isolated temp directory; zero TV or network access.
 */
public class TlsCertificateRenewalAndClockTest {

    private static final long MS_DAY = 24L * 3600L * 1000L;
    private static final long T_2020_11_16 = 1605526864000L; // 2020-11-16T11:41:04Z (AKAI pre-NTP RTC)
    private static final long T_2026_11_15 = 1794706509000L; // 2026-11-15T01:35:09Z
    private static final long T_2026_11_20 = T_2026_11_15 + 5L * MS_DAY;
    private static final long T_2026_12_19 = 1797706800000L; // 2026-12-19T19:00:00Z
    private static final long T_2052_01_01 = 2587680000000L; // 2052 (beyond UTCTime 2049)

    private static int passed = 0;
    private static int failed = 0;

    private static final class TempContext extends Context {
        private final File dir;
        TempContext(File dir) { this.dir = dir; }
        @Override public File getFilesDir() { return dir; }
    }

    private static final class FixedClock implements TlsCertificateManager.ClockProvider {
        volatile long nowMs;
        volatile long buildMs;
        volatile long ntpMs;
        FixedClock(long nowMs, long buildMs, long ntpMs) {
            this.nowMs = nowMs;
            this.buildMs = buildMs;
            this.ntpMs = ntpMs;
        }
        @Override public long currentTimeMillis() { return nowMs; }
        @Override public long getBuildTimeMillis() { return buildMs; }
        @Override public long queryNetworkTimeMillis() { return ntpMs; }
    }

    private static final class Fixture {
        final File dir;
        final Context ctx;
        final KeyPair caPair;
        final X509Certificate caCert;
        final String caFp;
        final String caPem;
        final char[] pass;

        Fixture(File dir, KeyPair caPair, X509Certificate caCert, String caFp, String caPem, char[] pass) {
            this.dir = dir;
            this.ctx = new TempContext(dir);
            this.caPair = caPair;
            this.caCert = caCert;
            this.caFp = caFp;
            this.caPem = caPem;
            this.pass = pass;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== TlsCertificateRenewalAndClockTest (P0 TLS/RTC Regression Suite) ===");
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair sharedCaPair = kpg.generateKeyPair();
        KeyPair altCaPair = kpg.generateKeyPair();
        KeyPair srvPair1 = kpg.generateKeyPair();
        KeyPair srvPair2 = kpg.generateKeyPair();

        runTest("1. Expired server cert (2020-2021) renews leaf preserving Root CA + wire TLS handshake",
                () -> testExpiredServerCertRenewal(sharedCaPair, srvPair1));
        runTest("2a. Pre-NTP 2020 clock blocks initial Root CA generation (zero files written)",
                TlsCertificateRenewalAndClockTest::testPreNtpBlocksInitialGeneration);
        runTest("2b. Pre-NTP 2020 clock preserves valid 2026-2027 keystore on IP change",
                () -> testPreNtpPreservesValidKeystore(sharedCaPair, srvPair1));
        runTest("2c. Pre-NTP 2020 clock refuses expired 2021 cert, then recovers after NTP sync to 2026",
                () -> testPreNtpRefusesExpiredThenRecoversAfterSync(sharedCaPair, srvPair1));
        runTest("2d. Regressed clock behind High-Water-Mark (post-CA NotBefore) rejected",
                () -> testHighWaterMarkRegressionBlocked(sharedCaPair, srvPair1));
        runTest("2e. Local clock with 2h NTP drift rejected before renewal",
                () -> testNtpDriftBlocksRenewal(sharedCaPair, srvPair1));
        runTest("2f. Clock beyond UTCTime safe bound (2052) rejected",
                () -> testFutureClockBoundRejected(sharedCaPair, srvPair1));
        runTest("3. Post-renewal reboot idempotence & cold-boot pre-NTP -> post-NTP cycle",
                () -> testRebootPersistenceAndIdempotence(sharedCaPair, srvPair1));
        runTest("4a. Mismatched ca_key.der rejected (CA_KEY_CERT_MISMATCH), previous keystore intact",
                () -> testMismatchedCaPrivateKeyRejected(sharedCaPair, altCaPair, srvPair1));
        runTest("4b. Corrupt/truncated ca_key.der rejected fail-closed",
                () -> testCorruptCaKeyRejected(sharedCaPair, srvPair1));
        runTest("4c. Expired Root CA fails closed without generating new Root CA",
                () -> testExpiredRootCaFailsClosed(sharedCaPair, srvPair1));
        runTest("4d. Tampered ca.pem on disk vs keystore akai_ca fails closed",
                () -> testTamperedCaPemFailsClosed(sharedCaPair, altCaPair, srvPair1));
        runTest("4e. Missing ca_key.der with expired server cert fails closed",
                () -> testMissingCaKeyWithExpiredLeafFailsClosed(sharedCaPair, srvPair1));
        runTest("5a. Save interruption before atomic swap preserves previous .p12 and .bak intact",
                () -> testSaveInterruptionPreservesPreviousAndBak(sharedCaPair, srvPair1, srvPair2));
        runTest("5b. saveKeystoreSafely rejects ROOT_CA_MISMATCH replacement",
                () -> testSaveRejectsDifferentRootCa(sharedCaPair, altCaPair, srvPair1, srvPair2));
        runTest("5c. saveKeystoreSafely rejects leaf not signed by akai_ca",
                () -> testSaveRejectsUnchainedLeaf(sharedCaPair, altCaPair, srvPair1, srvPair2));
        runTest("5d. Truncated primary .p12 self-heals from .bak preserving Root CA",
                () -> testTruncatedPrimaryRecoversFromBak(sharedCaPair, srvPair1));

        System.out.println("=== SUMMARY: passed=" + passed + " failed=" + failed + " ===");
        if (failed > 0) {
            System.exit(1);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void runTest(String name, ThrowingRunnable body) {
        TlsCertificateManager.resetInstanceForTesting();
        try {
            body.run();
            System.out.println("[PASS] " + name);
            passed++;
        } catch (Throwable t) {
            System.err.println("[FAIL] " + name + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
            t.printStackTrace(System.err);
            failed++;
        } finally {
            TlsCertificateManager.resetInstanceForTesting();
        }
    }

    private static File newTempDir(String label) throws IOException {
        Path p = Files.createTempDirectory("akai_tls_test_" + label + "_");
        return p.toFile();
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
            fos.flush();
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static Fixture createFixture(File dir, KeyPair caPair, KeyPair srvPair,
                                         long caNotBeforeMs, long caNotAfterMs,
                                         long srvNotBeforeMs, long srvNotAfterMs,
                                         String ip, boolean writeCaKey) throws Exception {
        X509Certificate caCert = TlsCertificateManager.generateCertificate(
                TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                caPair.getPublic(),
                TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                caPair.getPrivate(),
                new Date(caNotBeforeMs), new Date(caNotAfterMs),
                BigInteger.ONE, true, null, null);
        X509Certificate srvCert = TlsCertificateManager.generateCertificate(
                TlsCertificateManager.SERVER_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                srvPair.getPublic(),
                TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                caPair.getPrivate(),
                new Date(srvNotBeforeMs), new Date(srvNotAfterMs),
                BigInteger.valueOf(2L), false,
                Arrays.asList("akai-tv.local", "localhost", "akai.local", "akai-jarvis.lan"),
                Arrays.asList("127.0.0.1", ip));
        String caFp = TlsCertificateManager.computeSha256Fingerprint(caCert);
        String caPem = TlsCertificateManager.toPem(caCert);
        char[] pass = "0123456789abcdef0123456789abcdef".toCharArray();

        writeBytes(new File(dir, TlsCertificateManager.CA_CERT_FILE_NAME), caPem.getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(dir, TlsCertificateManager.CA_PEM_FILE_NAME), caPem.getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(dir, TlsCertificateManager.PASSWORD_FILE_NAME), new String(pass).getBytes(StandardCharsets.UTF_8));
        if (writeCaKey) {
            writeBytes(new File(dir, TlsCertificateManager.CA_KEY_FILE_NAME), caPair.getPrivate().getEncoded());
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, pass);
        ks.setCertificateEntry("akai_ca", caCert);
        ks.setKeyEntry("akai_server", srvPair.getPrivate(), pass, new Certificate[]{srvCert, caCert});
        try (FileOutputStream fos = new FileOutputStream(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME))) {
            ks.store(fos, pass);
        }
        return new Fixture(dir, caPair, caCert, caFp, caPem, pass);
    }

    private static KeyStore loadKs(File file, char[] pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(file)) {
            ks.load(fis, pass);
        }
        return ks;
    }

    private static boolean verifyWireHandshakeWithTrustedCa(SSLContext serverCtx, X509Certificate trustedCa) throws Exception {
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("orig_ca", trustedCa);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext clientCtx = SSLContext.getInstance("TLS");
        clientCtx.init(null, tmf.getTrustManagers(), new SecureRandom());

        SSLServerSocketFactory ssf = serverCtx.getServerSocketFactory();
        try (SSLServerSocket ss = (SSLServerSocket) ssf.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            CountDownLatch done = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try (SSLSocket s = (SSLSocket) ss.accept()) {
                    s.startHandshake();
                    s.getOutputStream().write("OK".getBytes(StandardCharsets.UTF_8));
                    s.getOutputStream().flush();
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            });
            t.start();
            SSLSocketFactory csf = clientCtx.getSocketFactory();
            try (SSLSocket cs = (SSLSocket) csf.createSocket("127.0.0.1", port)) {
                cs.setSoTimeout(4000);
                cs.startHandshake();
                Certificate[] peers = cs.getSession().getPeerCertificates();
                assertTrue(peers != null && peers.length >= 1, "No peer certs");
                X509Certificate leaf = (X509Certificate) peers[0];
                leaf.verify(trustedCa.getPublicKey());
                List<String> eku = leaf.getExtendedKeyUsage();
                assertTrue(eku != null && eku.contains("1.3.6.1.5.5.7.3.1"), "Missing serverAuth EKU");
            }
            done.await(3, TimeUnit.SECONDS);
            t.join(2000L);
            return true;
        }
    }

    private static void testExpiredServerCertRenewal(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("expired_renew");
        try {
            // Exact AKAI TV reproduction: CA valid 2026-2029, leaf minted under 2020-11-16 RTC (expires 2021-11-16)
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", true);
            byte[] oldKsBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());

            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            TlsCertificateManager mgr = TlsCertificateManager.getInstance();
            TlsCertificateManager.TlsInfo renewed = mgr.getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");

            assertTrue(renewed != null, "Renewed TlsInfo must not be null");
            assertTrue(fx.caFp.equals(renewed.caFingerprintSha256), "Root CA fingerprint must remain identical");
            assertTrue(fx.caPem.equals(renewed.caPem), "Root CA PEM must remain identical");
            assertTrue(renewed.notAfterMs > T_2026_12_19 + 300L * MS_DAY, "Renewed leaf must be valid ~1 year ahead");
            assertTrue(renewed.serverSanList.contains("192.168.1.8"), "Renewed leaf must include LAN IP SAN");

            // Verify .bak holds exact previous keystore bytes
            byte[] bakBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_BAK_FILE_NAME).toPath());
            assertTrue(Arrays.equals(oldKsBytes, bakBytes), ".bak must preserve exact previous keystore");

            // Verify disk CA bytes exact match and leaf chain valid
            KeyStore ks = loadKs(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME), fx.pass);
            X509Certificate diskCa = (X509Certificate) ks.getCertificate("akai_ca");
            X509Certificate diskSrv = (X509Certificate) ks.getCertificate("akai_server");
            assertTrue(Arrays.equals(fx.caCert.getEncoded(), diskCa.getEncoded()), "Disk CA bytes changed");
            diskSrv.verify(fx.caCert.getPublicKey());
            assertTrue(diskSrv.getNotAfter().getTime() <= fx.caCert.getNotAfter().getTime(), "Leaf cannot outlive CA");

            // Real wire TLS handshake trusting ONLY original CA
            SSLContext sslCtx = mgr.createSSLContext(fx.ctx, "192.168.1.8");
            assertTrue(sslCtx != null, "SSLContext must be created");
            assertTrue(verifyWireHandshakeWithTrustedCa(sslCtx, fx.caCert), "Wire TLS handshake failed");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testPreNtpBlocksInitialGeneration() throws Exception {
        File dir = newTempDir("pre_ntp_init");
        try {
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2020_11_16, T_2020_11_16, -1L));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(new TempContext(dir), "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("CLOCK_BEFORE_MIN_FLOOR");
            }
            assertTrue(threw, "Expected IllegalStateException CLOCK_BEFORE_MIN_FLOOR");
            File[] files = dir.listFiles();
            assertTrue(files == null || files.length == 0, "Zero files may be written under pre-NTP clock");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testPreNtpPreservesValidKeystore(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("pre_ntp_preserve");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            File ksFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME);
            byte[] beforeBytes = Files.readAllBytes(ksFile.toPath());

            // Cold boot before NTP: clock is 2020-11-16 and IP changed
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2020_11_16, T_2020_11_16, -1L));
            TlsCertificateManager.TlsInfo info = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.99");
            assertTrue(info != null && fx.caFp.equals(info.caFingerprintSha256), "Should return existing valid TlsInfo");
            byte[] afterBytes = Files.readAllBytes(ksFile.toPath());
            assertTrue(Arrays.equals(beforeBytes, afterBytes), "Keystore MUST NOT be rewritten under pre-NTP clock");
            assertTrue(!new File(dir, TlsCertificateManager.KEYSTORE_BAK_FILE_NAME).exists(), "No .bak churn allowed");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testPreNtpRefusesExpiredThenRecoversAfterSync(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("pre_ntp_expired_recover");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", true);
            File ksFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME);
            byte[] beforeBytes = Files.readAllBytes(ksFile.toPath());

            FixedClock clock = new FixedClock(T_2020_11_16, T_2020_11_16, -1L);
            TlsCertificateManager.setClockProviderForTesting(clock);
            TlsCertificateManager mgr = TlsCertificateManager.getInstance();
            boolean threw = false;
            try {
                mgr.getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("Orologio non attendibile");
            }
            assertTrue(threw, "Pre-NTP clock with expired leaf must fail closed");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(ksFile.toPath())), "Keystore untouched before NTP");

            // Now NTP syncs to 2026-12-19 and RemoteServerService calls notifySystemTimeSynced()
            clock.nowMs = T_2026_12_19;
            clock.ntpMs = T_2026_12_19;
            mgr.notifySystemTimeSynced();
            TlsCertificateManager.TlsInfo recovered = mgr.getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            assertTrue(recovered != null && fx.caFp.equals(recovered.caFingerprintSha256), "Recovery must preserve CA");
            assertTrue(recovered.notAfterMs > T_2026_12_19 + 300L * MS_DAY, "Recovered leaf must be valid");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testHighWaterMarkRegressionBlocked(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("hwm_regression");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            FixedClock clock = new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19);
            TlsCertificateManager.setClockProviderForTesting(clock);
            TlsCertificateManager mgr = TlsCertificateManager.getInstance();
            // First load records HWM = T_2026_12_19
            assertTrue(mgr.getOrGenerateTlsInfo(fx.ctx, "192.168.1.8") != null, "Initial load failed");

            // Clock regresses to 2026-11-20 (still AFTER ca.NotBefore 2026-11-15, BEFORE HWM 2026-12-19!)
            byte[] beforeBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());
            clock.nowMs = T_2026_11_20;
            clock.ntpMs = -1L;
            TlsCertificateManager.ClockTrustResult trust = TlsCertificateManager.assessClockTrust(T_2026_11_20, fx.caCert, dir, true);
            assertTrue(!trust.trusted && "CLOCK_BEFORE_HIGH_WATER_MARK".equals(trust.reason),
                    "Expected CLOCK_BEFORE_HIGH_WATER_MARK, got " + trust.reason);
            mgr.notifySystemTimeSynced();
            TlsCertificateManager.TlsInfo info = mgr.getOrGenerateTlsInfo(fx.ctx, "192.168.1.77");
            assertTrue(info != null && fx.caFp.equals(info.caFingerprintSha256), "Must preserve CA");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath())),
                    "Keystore must NOT be renewed while regressed behind HWM");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testNtpDriftBlocksRenewal(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("ntp_drift");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", true);
            // Local clock claims 2026-12-19, NTP disagrees by 2 hours
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19 + 2L * 3600L * 1000L));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("CLOCK_DRIFT_VS_NTP");
            }
            assertTrue(threw, "Expected CLOCK_DRIFT_VS_NTP rejection");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testFutureClockBoundRejected(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("future_2052");
        try {
            // (a) Intact 2026-2027 keystore + clock jumped to 2052: preserves keystore untouched, refuses renewal
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            byte[] beforeBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2052_01_01, T_2020_11_16, -1L));
            TlsCertificateManager.ClockTrustResult trust = TlsCertificateManager.assessClockTrust(T_2052_01_01, fx.caCert, dir, true);
            assertTrue(!trust.trusted && "CLOCK_AFTER_MAX_BOUND".equals(trust.reason),
                    "Expected CLOCK_AFTER_MAX_BOUND from assessClockTrust, got " + trust.reason);
            TlsCertificateManager.TlsInfo preserved = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            assertTrue(preserved != null && fx.caFp.equals(preserved.caFingerprintSha256), "Intact keystore should be preserved");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath())),
                    "Keystore untouched on 2052 clock");
            assertTrue(!new File(dir, TlsCertificateManager.KEYSTORE_BAK_FILE_NAME).exists(), "No renewal write allowed on 2052 clock");

            // (b) Fresh dir + clock jumped to 2052: fails closed without writing any files
            File emptyDir = newTempDir("future_2052_empty");
            try {
                TlsCertificateManager.resetInstanceForTesting();
                TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2052_01_01, T_2020_11_16, -1L));
                boolean threw = false;
                try {
                    TlsCertificateManager.getInstance().getOrGenerateTlsInfo(new TempContext(emptyDir), "192.168.1.8");
                } catch (IllegalStateException ex) {
                    threw = ex.getMessage() != null && ex.getMessage().contains("CLOCK_AFTER_MAX_BOUND");
                }
                assertTrue(threw, "Expected CLOCK_AFTER_MAX_BOUND rejection on fresh init");
                File[] created = emptyDir.listFiles();
                assertTrue(created == null || created.length == 0, "Zero files may be written on 2052 clock");
            } finally {
                deleteTree(emptyDir);
            }
        } finally {
            deleteTree(dir);
        }
    }

    private static void testRebootPersistenceAndIdempotence(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("reboot_idem");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", true);
            FixedClock clock = new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19);
            TlsCertificateManager.setClockProviderForTesting(clock);
            TlsCertificateManager.TlsInfo first = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            BigInteger serial1 = ((X509Certificate) loadKs(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME), fx.pass).getCertificate("akai_server")).getSerialNumber();

            // Reboot 1: pre-NTP 2020 clock
            TlsCertificateManager.resetInstanceForTesting();
            clock.nowMs = T_2020_11_16;
            clock.ntpMs = -1L;
            TlsCertificateManager.setClockProviderForTesting(clock);
            TlsCertificateManager.TlsInfo preNtp = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            assertTrue(preNtp != null && fx.caFp.equals(preNtp.caFingerprintSha256), "Pre-NTP reboot must keep CA");

            // Reboot 2: NTP synced back to 2026-12-19 -> identical serial (no unnecessary renewal)
            TlsCertificateManager.resetInstanceForTesting();
            clock.nowMs = T_2026_12_19;
            clock.ntpMs = T_2026_12_19;
            TlsCertificateManager.setClockProviderForTesting(clock);
            TlsCertificateManager.TlsInfo after = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            BigInteger serial2 = ((X509Certificate) loadKs(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME), fx.pass).getCertificate("akai_server")).getSerialNumber();
            assertTrue(serial1.equals(serial2), "Leaf serial must stay identical across reboot");
            assertTrue(first.caFingerprintSha256.equals(after.caFingerprintSha256), "CA fingerprint must stay identical");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testMismatchedCaPrivateKeyRejected(KeyPair caPair, KeyPair altCaPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("ca_key_mismatch");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", false);
            writeBytes(new File(dir, TlsCertificateManager.CA_KEY_FILE_NAME), altCaPair.getPrivate().getEncoded());
            byte[] beforeBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());

            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("CA_KEY_CERT_MISMATCH");
            }
            assertTrue(threw, "Expected CA_KEY_CERT_MISMATCH");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath())),
                    "Previous keystore must stay untouched on CA key mismatch");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testCorruptCaKeyRejected(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("ca_key_corrupt");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", false);
            writeBytes(new File(dir, TlsCertificateManager.CA_KEY_FILE_NAME), new byte[]{1, 2, 3, 4, 5});
            byte[] beforeBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());

            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("Rifiuto rigenerazione automatica");
            }
            assertTrue(threw, "Expected fail-closed refusal on corrupt ca_key.der");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath())),
                    "Keystore untouched on corrupt ca_key.der");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testExpiredRootCaFailsClosed(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("expired_ca");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 300L * MS_DAY,
                    "192.168.1.8", true);
            byte[] beforeBytes = Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath());

            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("CA_EXPIRED_OR_CLOCK_FUTURE");
            }
            assertTrue(threw, "Expected CA_EXPIRED_OR_CLOCK_FUTURE refusal");
            assertTrue(Arrays.equals(beforeBytes, Files.readAllBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME).toPath())),
                    "Must never silently replace expired Root CA");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testTamperedCaPemFailsClosed(KeyPair caPair, KeyPair altCaPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("tampered_pem");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            X509Certificate rogueCa = TlsCertificateManager.generateCertificate(
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPublic(),
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPrivate(),
                    new Date(T_2026_11_15), new Date(T_2026_11_15 + 3L * 365L * MS_DAY),
                    BigInteger.TEN, true, null, null);
            writeBytes(new File(dir, TlsCertificateManager.CA_PEM_FILE_NAME), TlsCertificateManager.toPem(rogueCa).getBytes(StandardCharsets.UTF_8));

            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("CA_PEM_MISMATCH");
            }
            assertTrue(threw, "Expected CA_PEM_MISMATCH fail-closed refusal");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testMissingCaKeyWithExpiredLeafFailsClosed(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("missing_cakey_exp");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", false);
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            boolean threw = false;
            try {
                TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            } catch (IllegalStateException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("ca_key.der mancante");
            }
            assertTrue(threw, "Expected fail-closed refusal when ca_key.der missing and leaf expired");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testSaveInterruptionPreservesPreviousAndBak(KeyPair caPair, KeyPair srvPair1, KeyPair srvPair2) throws Exception {
        File dir = newTempDir("save_interrupt");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair1,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            File ksFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME);
            File bakFile = new File(dir, TlsCertificateManager.KEYSTORE_BAK_FILE_NAME);
            File tmpFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME + ".tmp");
            byte[] origBytes = Files.readAllBytes(ksFile.toPath());

            X509Certificate newSrv = TlsCertificateManager.generateCertificate(
                    TlsCertificateManager.SERVER_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    srvPair2.getPublic(),
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    caPair.getPrivate(),
                    new Date(T_2026_12_19 - 60000L), new Date(T_2026_12_19 + 365L * MS_DAY),
                    BigInteger.valueOf(99L), false,
                    Arrays.asList("akai-tv.local", "localhost"),
                    Arrays.asList("127.0.0.1", "192.168.1.8"));
            KeyStore newKs = KeyStore.getInstance("PKCS12");
            newKs.load(null, fx.pass);
            newKs.setCertificateEntry("akai_ca", fx.caCert);
            newKs.setKeyEntry("akai_server", srvPair2.getPrivate(), fx.pass, new Certificate[]{newSrv, fx.caCert});

            TlsCertificateManager.sSaveHookBeforeSwapForTest = () -> {
                throw new RuntimeException("SIMULATED_POWER_LOSS_BEFORE_SWAP");
            };
            boolean threw = false;
            try {
                TlsCertificateManager.saveKeystoreSafely(newKs, ksFile, fx.pass);
            } catch (RuntimeException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("SIMULATED_POWER_LOSS_BEFORE_SWAP");
            } finally {
                TlsCertificateManager.sSaveHookBeforeSwapForTest = null;
            }
            assertTrue(threw, "Expected injected interruption exception");
            assertTrue(!tmpFile.exists(), ".tmp must be cleaned after interrupted save");
            assertTrue(Arrays.equals(origBytes, Files.readAllBytes(ksFile.toPath())), "Primary keystore must remain unchanged");
            assertTrue(bakFile.exists() && Arrays.equals(origBytes, Files.readAllBytes(bakFile.toPath())), ".bak must hold exact previous keystore");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testSaveRejectsDifferentRootCa(KeyPair caPair, KeyPair altCaPair, KeyPair srvPair1, KeyPair srvPair2) throws Exception {
        File dir = newTempDir("save_diff_ca");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair1,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            File ksFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME);
            byte[] origBytes = Files.readAllBytes(ksFile.toPath());

            X509Certificate rogueCa = TlsCertificateManager.generateCertificate(
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPublic(),
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPrivate(),
                    new Date(T_2026_11_15), new Date(T_2026_11_15 + 3L * 365L * MS_DAY),
                    BigInteger.ONE, true, null, null);
            X509Certificate rogueSrv = TlsCertificateManager.generateCertificate(
                    TlsCertificateManager.SERVER_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    srvPair2.getPublic(),
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPrivate(),
                    new Date(T_2026_12_19 - 60000L), new Date(T_2026_12_19 + 365L * MS_DAY),
                    BigInteger.valueOf(7L), false,
                    Collections.singletonList("akai-tv.local"),
                    Collections.singletonList("127.0.0.1"));
            KeyStore rogueKs = KeyStore.getInstance("PKCS12");
            rogueKs.load(null, fx.pass);
            rogueKs.setCertificateEntry("akai_ca", rogueCa);
            rogueKs.setKeyEntry("akai_server", srvPair2.getPrivate(), fx.pass, new Certificate[]{rogueSrv, rogueCa});

            boolean threw = false;
            try {
                TlsCertificateManager.saveKeystoreSafely(rogueKs, ksFile, fx.pass);
            } catch (IOException ex) {
                threw = ex.getMessage() != null && ex.getMessage().contains("ROOT_CA_MISMATCH");
            }
            assertTrue(threw, "Expected ROOT_CA_MISMATCH");
            assertTrue(Arrays.equals(origBytes, Files.readAllBytes(ksFile.toPath())), "Original keystore untouched");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testSaveRejectsUnchainedLeaf(KeyPair caPair, KeyPair altCaPair, KeyPair srvPair1, KeyPair srvPair2) throws Exception {
        File dir = newTempDir("save_bad_leaf");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair1,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2026_11_15, T_2026_11_15 + 365L * MS_DAY,
                    "192.168.1.8", true);
            File ksFile = new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME);
            byte[] origBytes = Files.readAllBytes(ksFile.toPath());

            X509Certificate badLeaf = TlsCertificateManager.generateCertificate(
                    TlsCertificateManager.SERVER_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    srvPair2.getPublic(),
                    TlsCertificateManager.CA_COMMON_NAME, TlsCertificateManager.CA_ORGANIZATION, TlsCertificateManager.CA_COUNTRY,
                    altCaPair.getPrivate(), // WRONG signer!
                    new Date(T_2026_12_19 - 60000L), new Date(T_2026_12_19 + 365L * MS_DAY),
                    BigInteger.valueOf(8L), false,
                    Collections.singletonList("akai-tv.local"),
                    Collections.singletonList("127.0.0.1"));
            KeyStore badKs = KeyStore.getInstance("PKCS12");
            badKs.load(null, fx.pass);
            badKs.setCertificateEntry("akai_ca", fx.caCert);
            badKs.setKeyEntry("akai_server", srvPair2.getPrivate(), fx.pass, new Certificate[]{badLeaf, fx.caCert});

            boolean threw = false;
            try {
                TlsCertificateManager.saveKeystoreSafely(badKs, ksFile, fx.pass);
            } catch (Exception ex) {
                threw = true;
            }
            assertTrue(threw, "Expected rejection for unchained leaf cert");
            assertTrue(Arrays.equals(origBytes, Files.readAllBytes(ksFile.toPath())), "Original keystore untouched");
        } finally {
            deleteTree(dir);
        }
    }

    private static void testTruncatedPrimaryRecoversFromBak(KeyPair caPair, KeyPair srvPair) throws Exception {
        File dir = newTempDir("recover_bak");
        try {
            Fixture fx = createFixture(dir, caPair, srvPair,
                    T_2026_11_15, T_2026_11_15 + 3L * 365L * MS_DAY,
                    T_2020_11_16, T_2020_11_16 + 365L * MS_DAY,
                    "192.168.1.8", true);
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            // Renew once to create valid .bak
            TlsCertificateManager.TlsInfo first = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            assertTrue(first != null, "Renewal failed");

            // Corrupt primary .p12 with garbage bytes
            writeBytes(new File(dir, TlsCertificateManager.KEYSTORE_FILE_NAME), new byte[]{(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF});
            TlsCertificateManager.resetInstanceForTesting();
            TlsCertificateManager.setClockProviderForTesting(new FixedClock(T_2026_12_19, T_2020_11_16, T_2026_12_19));
            TlsCertificateManager.TlsInfo recovered = TlsCertificateManager.getInstance().getOrGenerateTlsInfo(fx.ctx, "192.168.1.8");
            assertTrue(recovered != null && fx.caFp.equals(recovered.caFingerprintSha256), "Recovery from .bak must preserve CA");
            assertTrue(recovered.notAfterMs > T_2026_12_19 + 300L * MS_DAY, "Recovered keystore must hold valid renewed leaf");
        } finally {
            deleteTree(dir);
        }
    }
}
