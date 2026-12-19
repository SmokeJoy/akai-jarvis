package it.akai.customremote;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * TlsCertificateManager: Gestore crittografico embedded per la CA Locale e i Certificati SAN (Milestone M2).
 *
 * Genera ed archivia esclusivamente nello storage privato dell'app su TV:
 * 1. Root Certificate Authority locale autofirmata (RSA 2048-bit, 3 anni di validità).
 * 2. Certificato server firmato dalla CA locale con Subject Alternative Names (SAN):
 *    - IP: 127.0.0.1, <IP LAN TV dinamico>
 *    - DNS: akai-tv.local, localhost, akai.local, akai-jarvis.lan
 * 3. Keystore PKCS#12 protetto da passphrase crittografica casuale a 256-bit generata on-device.
 * 4. Calcolo impronta SHA-256 della CA per verifica visiva anti-MITM a schermo prima del trust su iOS/Android.
 *
 * Zero chiavi o certificati hardcoded nel repository (garanzia di sicurezza fail-closed).
 */
public class TlsCertificateManager {
    private static final String TAG = "AKAI_TlsCertMgr";

    public static final String KEYSTORE_FILE_NAME = "server_keystore.p12";
    public static final String KEYSTORE_BAK_FILE_NAME = "server_keystore.p12.bak";
    public static final String PASSWORD_FILE_NAME = "server_keystore.pass";
    public static final String CA_CERT_FILE_NAME = "ca.crt";
    public static final String CA_PEM_FILE_NAME = "ca.pem";
    public static final String CA_KEY_FILE_NAME = "ca_key.der";
    public static final String CLOCK_HWM_FILE_NAME = "tls_clock_hwm.txt";

    // Limiti prudenziali anti-RTC pre-NTP e compatibilità ASN.1 UTCTime (fino al 2049-12-31)
    public static final long MIN_TRUSTED_EPOCH_MS = 1735689600000L; // 2025-01-01T00:00:00Z
    public static final long MAX_TRUSTED_EPOCH_MS = 2524607999000L; // 2049-12-31T23:59:59Z
    public static final long RENEWAL_MARGIN_MS = 7L * 24 * 3600 * 1000L;
    public static final long MAX_CLOCK_SKEW_MS = 5L * 60 * 1000L;
    public static final long MAX_BACKWARD_HWM_SKEW_MS = 10L * 60 * 1000L;
    public static final long MIN_LEAF_VALIDITY_MS = 24L * 3600 * 1000L;
    public static final long MAX_NTP_DRIFT_MS = 5L * 60 * 1000L;
    private static final long NTP_EPOCH_OFFSET_SECONDS = 2208988800L;
    private static final long FIRMWARE_BUILD_PROXIMITY_MS = 7L * 24 * 3600 * 1000L;
    private static final String[] DEFAULT_NTP_SERVERS = new String[]{"time.google.com", "pool.ntp.org"};

    public interface ClockProvider {
        long currentTimeMillis();
        long getBuildTimeMillis();
        long queryNetworkTimeMillis();
    }

    public static final class ClockTrustResult {
        public final boolean trusted;
        public final String reason;
        public final long observedNowMs;
        public final long highWaterMarkMs;

        public ClockTrustResult(boolean trusted, String reason, long observedNowMs, long highWaterMarkMs) {
            this.trusted = trusted;
            this.reason = reason;
            this.observedNowMs = observedNowMs;
            this.highWaterMarkMs = highWaterMarkMs;
        }
    }

    private static final ClockProvider DEFAULT_CLOCK_PROVIDER = new ClockProvider() {
        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public long getBuildTimeMillis() {
            try {
                Class<?> buildClass = Class.forName("android.os.Build");
                return buildClass.getField("TIME").getLong(null);
            } catch (Throwable ignored) {
                return 0L;
            }
        }

        @Override
        public long queryNetworkTimeMillis() {
            if (sAppContext == null) {
                return -1L;
            }
            // Rispetta STRICT_LOCAL_ONLY senza creare dipendenze compile-time con AkaiAiController
            try {
                Class<?> ctrl = Class.forName("it.akai.customremote.ai.AkaiAiController");
                Object strict = ctrl.getMethod("isStrictLocalOnly").invoke(null);
                if (Boolean.TRUE.equals(strict)) {
                    return -1L;
                }
            } catch (Throwable ignored) {}

            final AtomicLong result = new AtomicLong(-1L);
            Thread probe = new Thread(new Runnable() {
                @Override
                public void run() {
                    for (String host : DEFAULT_NTP_SERVERS) {
                        long sample = querySntpServer(host, 1200);
                        if (sample > 0L) {
                            result.set(sample);
                            return;
                        }
                    }
                }
            }, "akai-tls-sntp-probe");
            probe.setDaemon(true);
            probe.start();
            try {
                probe.join(2800L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return result.get();
        }
    };

    private static volatile ClockProvider sClockProvider = DEFAULT_CLOCK_PROVIDER;
    static volatile Runnable sSaveHookBeforeSwapForTest = null;

    public static synchronized void setClockProviderForTesting(ClockProvider provider) {
        sClockProvider = (provider != null) ? provider : DEFAULT_CLOCK_PROVIDER;
    }

    private static long querySntpServer(String host, int timeoutMs) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(timeoutMs);
            byte[] buf = new byte[48];
            buf[0] = 0x1B; // LI=0, VN=3, Mode=3 (client)
            InetAddress addr = InetAddress.getByName(host);
            DatagramPacket req = new DatagramPacket(buf, buf.length, addr, 123);
            long t0 = System.nanoTime();
            socket.send(req);

            byte[] respBuf = new byte[48];
            DatagramPacket resp = new DatagramPacket(respBuf, respBuf.length);
            socket.receive(resp);
            long rttMs = (System.nanoTime() - t0) / 1_000_000L;
            if (resp.getLength() < 48 || rttMs < 0L || rttMs > 5000L) {
                return -1L;
            }
            int mode = respBuf[0] & 0x07;
            int stratum = respBuf[1] & 0xFF;
            if ((mode != 4 && mode != 5) || stratum < 1 || stratum > 15) {
                return -1L;
            }
            long seconds = ((respBuf[40] & 0xFFL) << 24)
                    | ((respBuf[41] & 0xFFL) << 16)
                    | ((respBuf[42] & 0xFFL) << 8)
                    | (respBuf[43] & 0xFFL);
            if (seconds == 0L || seconds < NTP_EPOCH_OFFSET_SECONDS) {
                return -1L;
            }
            long fraction = ((respBuf[44] & 0xFFL) << 24)
                    | ((respBuf[45] & 0xFFL) << 16)
                    | ((respBuf[46] & 0xFFL) << 8)
                    | (respBuf[47] & 0xFFL);
            long unixSeconds = seconds - NTP_EPOCH_OFFSET_SECONDS;
            long ms = (unixSeconds * 1000L) + ((fraction * 1000L) >> 32) + (rttMs / 2L);
            if (ms < MIN_TRUSTED_EPOCH_MS || ms > MAX_TRUSTED_EPOCH_MS) {
                return -1L;
            }
            return ms;
        } catch (Throwable ignored) {
            return -1L;
        } finally {
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }

    public static final String CA_COMMON_NAME = "AKAI Jarvis Local CA";
    public static final String CA_ORGANIZATION = "AKAI Local Secure Remote";
    public static final String CA_COUNTRY = "IT";

    public static final String SERVER_COMMON_NAME = "akai-tv.local";
    public static final int HTTPS_PORT = 8443;

    private static TlsCertificateManager sInstance = null;

    public static class TlsInfo {
        public final String caFingerprintSha256;
        public final String caPem;
        public final List<String> serverSanList;
        public final long notAfterMs;
        public final File keystoreFile;
        public final char[] keyPassword;

        public TlsInfo(String caFingerprintSha256, String caPem, List<String> serverSanList,
                       long notAfterMs, File keystoreFile, char[] keyPassword) {
            this.caFingerprintSha256 = caFingerprintSha256;
            this.caPem = caPem;
            this.serverSanList = serverSanList;
            this.notAfterMs = notAfterMs;
            this.keystoreFile = keystoreFile;
            this.keyPassword = keyPassword;
        }
    }

    private TlsInfo cachedTlsInfo = null;

    private static Context sAppContext = null;

    public static void setApplicationContext(Context context) {
        if (context != null) {
            sAppContext = context.getApplicationContext();
        }
    }

    public static synchronized TlsCertificateManager getInstance() {
        if (sInstance == null) {
            sInstance = new TlsCertificateManager();
        }
        return sInstance;
    }

    public static synchronized void resetInstanceForTesting() {
        sInstance = null;
        sAppContext = null;
        sClockProvider = DEFAULT_CLOCK_PROVIDER;
        sSaveHookBeforeSwapForTest = null;
    }

    /**
     * Notifica che l'orologio di sistema / fuso orario è stato aggiornato (es. sync NTP post-boot).
     * Invalida l'eventuale cache in RAM così la prossima chiamata riesamina subito validità e rinnovo TLS.
     */
    public synchronized void notifySystemTimeSynced() {
        cachedTlsInfo = null;
    }

    private static long readClockHighWaterMark(File filesDir, X509Certificate caX509) {
        long hwm = 0L;
        if (filesDir != null) {
            File hwmFile = new File(filesDir, CLOCK_HWM_FILE_NAME);
            if (hwmFile.exists() && hwmFile.length() > 0 && hwmFile.length() <= 64) {
                try {
                    String raw = readStringFromFile(hwmFile).trim();
                    long parsed = Long.parseLong(raw);
                    if (parsed >= MIN_TRUSTED_EPOCH_MS && parsed <= MAX_TRUSTED_EPOCH_MS) {
                        hwm = parsed;
                    }
                } catch (Exception ignored) {}
            }
        }
        if (caX509 != null && caX509.getNotBefore() != null) {
            long caNb = caX509.getNotBefore().getTime();
            if (caNb >= MIN_TRUSTED_EPOCH_MS && caNb <= MAX_TRUSTED_EPOCH_MS && caNb > hwm) {
                hwm = caNb;
            }
        }
        return hwm;
    }

    private static void updateClockHighWaterMark(File filesDir, long trustedNowMs) {
        if (filesDir == null || trustedNowMs < MIN_TRUSTED_EPOCH_MS || trustedNowMs > MAX_TRUSTED_EPOCH_MS) {
            return;
        }
        File hwmFile = new File(filesDir, CLOCK_HWM_FILE_NAME);
        long current = readClockHighWaterMark(filesDir, null);
        if (trustedNowMs <= current) {
            return;
        }
        File tmpFile = new File(filesDir, CLOCK_HWM_FILE_NAME + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(String.valueOf(trustedNowMs).getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            tmpFile.setReadable(false, false);
            tmpFile.setReadable(true, true);
            tmpFile.setWritable(false, false);
            tmpFile.setWritable(true, true);
            try {
                Files.move(tmpFile.toPath(), hwmFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception moveEx) {
                Files.move(tmpFile.toPath(), hwmFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            hwmFile.setReadable(false, false);
            hwmFile.setReadable(true, true);
            hwmFile.setWritable(false, false);
            hwmFile.setWritable(true, true);
        } catch (Exception e) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
            Log.w(TAG, "Aggiornamento high-water-mark orologio ignorato: " + e.getMessage());
        }
    }

    public static ClockTrustResult assessClockTrust(long nowMs, X509Certificate caX509, File filesDir, boolean probeNetworkTime) {
        ClockProvider clock = sClockProvider;
        long hwm = readClockHighWaterMark(filesDir, caX509);
        if (nowMs < MIN_TRUSTED_EPOCH_MS) {
            return new ClockTrustResult(false, "CLOCK_BEFORE_MIN_FLOOR", nowMs, hwm);
        }
        if (nowMs > MAX_TRUSTED_EPOCH_MS) {
            return new ClockTrustResult(false, "CLOCK_AFTER_MAX_BOUND", nowMs, hwm);
        }
        long buildTime = clock.getBuildTimeMillis();
        if (buildTime > 0L) {
            if (nowMs < buildTime) {
                return new ClockTrustResult(false, "CLOCK_BEFORE_OS_BUILD", nowMs, hwm);
            }
            if (buildTime < MIN_TRUSTED_EPOCH_MS && Math.abs(nowMs - buildTime) < FIRMWARE_BUILD_PROXIMITY_MS) {
                return new ClockTrustResult(false, "CLOCK_STUCK_AT_FIRMWARE_BUILD", nowMs, hwm);
            }
        }
        if (hwm > 0L && (nowMs + MAX_BACKWARD_HWM_SKEW_MS) < hwm) {
            return new ClockTrustResult(false, "CLOCK_BEFORE_HIGH_WATER_MARK", nowMs, hwm);
        }
        if (caX509 != null) {
            long caNb = caX509.getNotBefore().getTime();
            long caNa = caX509.getNotAfter().getTime();
            if ((nowMs + MAX_CLOCK_SKEW_MS) < caNb) {
                return new ClockTrustResult(false, "CLOCK_BEFORE_CA_NOT_BEFORE", nowMs, hwm);
            }
            if (nowMs >= (caNa - MIN_LEAF_VALIDITY_MS)) {
                return new ClockTrustResult(false, "CA_EXPIRED_OR_CLOCK_FUTURE", nowMs, hwm);
            }
        }
        if (probeNetworkTime) {
            long ntpNow = clock.queryNetworkTimeMillis();
            if (ntpNow > 0L) {
                if (ntpNow < MIN_TRUSTED_EPOCH_MS || ntpNow > MAX_TRUSTED_EPOCH_MS) {
                    return new ClockTrustResult(false, "NTP_SAMPLE_OUT_OF_BOUNDS", nowMs, hwm);
                }
                if (Math.abs(nowMs - ntpNow) > MAX_NTP_DRIFT_MS) {
                    return new ClockTrustResult(false, "CLOCK_DRIFT_VS_NTP", nowMs, hwm);
                }
            }
        }
        return new ClockTrustResult(true, "CLOCK_TRUSTED", nowMs, hwm);
    }

    private static X509Certificate parseCertFromPemFile(File pemFile) throws Exception {
        byte[] bytes = Files.readAllBytes(pemFile.toPath());
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(bytes));
    }

    private static void verifyCaCertificateIntegrity(X509Certificate caX509, File caPemFile, File caCrtFile) throws Exception {
        if (caX509 == null) {
            throw new SecurityException("CA_MISSING: certificato Root CA assente nel keystore.");
        }
        if (caX509.getBasicConstraints() < 0) {
            throw new SecurityException("CA_INVALID_CONSTRAINTS: il certificato Root CA non ha BasicConstraints CA=true.");
        }
        caX509.verify(caX509.getPublicKey());
        byte[] expectedEncoded = caX509.getEncoded();
        if (caPemFile != null && caPemFile.exists() && caPemFile.length() > 0) {
            X509Certificate pemCert = parseCertFromPemFile(caPemFile);
            if (!Arrays.equals(pemCert.getEncoded(), expectedEncoded)) {
                throw new SecurityException("CA_PEM_MISMATCH: ca.pem su disco non corrisponde alla Root CA nel keystore.");
            }
        }
        if (caCrtFile != null && caCrtFile.exists() && caCrtFile.length() > 0) {
            X509Certificate crtCert = parseCertFromPemFile(caCrtFile);
            if (!Arrays.equals(crtCert.getEncoded(), expectedEncoded)) {
                throw new SecurityException("CA_CRT_MISMATCH: ca.crt su disco non corrisponde alla Root CA nel keystore.");
            }
        }
    }

    private static void verifyPrivateKeyMatchesPublicKey(PrivateKey privKey, PublicKey pubKey, String roleLabel) throws Exception {
        if (!(privKey instanceof RSAPrivateKey) || !(pubKey instanceof RSAPublicKey)) {
            throw new SecurityException(roleLabel + "_KEY_TYPE_INVALID: richiesta coppia di chiavi RSA.");
        }
        RSAPrivateKey rsaPriv = (RSAPrivateKey) privKey;
        RSAPublicKey rsaPub = (RSAPublicKey) pubKey;
        if (!rsaPriv.getModulus().equals(rsaPub.getModulus())) {
            throw new SecurityException(roleLabel + "_KEY_CERT_MISMATCH: modulo RSA non corrispondente.");
        }
        if (privKey instanceof RSAPrivateCrtKey) {
            BigInteger privExp = ((RSAPrivateCrtKey) privKey).getPublicExponent();
            if (privExp != null && !privExp.equals(rsaPub.getPublicExponent())) {
                throw new SecurityException(roleLabel + "_KEY_CERT_MISMATCH: esponente pubblico RSA non corrispondente.");
            }
        }
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(privKey);
        signer.update(challenge);
        byte[] signature = signer.sign();

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pubKey);
        verifier.update(challenge);
        if (!verifier.verify(signature)) {
            throw new SecurityException(roleLabel + "_KEY_CERT_MISMATCH: prova crittografica di possesso fallita.");
        }
    }

    private static boolean isPrivateKeyMatchingCertQuietly(Key key, X509Certificate cert) {
        if (!(key instanceof PrivateKey) || cert == null) return false;
        try {
            verifyPrivateKeyMatchesPublicKey((PrivateKey) key, cert.getPublicKey(), "SERVER");
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void verifyServerCertChainAndAttributes(X509Certificate serverCert, PrivateKey serverPriv,
                                                           X509Certificate caCert, String expectedIp,
                                                           long nowMs) throws Exception {
        serverCert.verify(caCert.getPublicKey());
        if (!serverCert.getIssuerX500Principal().equals(caCert.getSubjectX500Principal())) {
            throw new SecurityException("SERVER_ISSUER_MISMATCH: issuer diverso dal subject della Root CA.");
        }
        verifyPrivateKeyMatchesPublicKey(serverPriv, serverCert.getPublicKey(), "SERVER");
        List<String> eku = serverCert.getExtendedKeyUsage();
        if (eku == null || !eku.contains("1.3.6.1.5.5.7.3.1") || eku.contains("1.3.6.1.5.5.7.3.2")) {
            throw new SecurityException("SERVER_EKU_INVALID: richiesto serverAuth senza clientAuth.");
        }
        List<String> sans = extractSanStrings(serverCert);
        if (!sans.contains("127.0.0.1") || !sans.contains(SERVER_COMMON_NAME)) {
            throw new SecurityException("SERVER_SAN_INVALID: SAN obbligatori mancanti.");
        }
        if (expectedIp != null && !expectedIp.trim().isEmpty() && !"127.0.0.1".equals(expectedIp.trim())
                && !sans.contains(expectedIp.trim())) {
            throw new SecurityException("SERVER_SAN_INVALID: IP LAN atteso assente nei SAN.");
        }
        long nb = serverCert.getNotBefore().getTime();
        long na = serverCert.getNotAfter().getTime();
        if (nb > nowMs || na <= nowMs || na > caCert.getNotAfter().getTime()) {
            throw new SecurityException("SERVER_VALIDITY_INVALID: finestra temporale del certificato server non valida.");
        }
    }

    private static BigInteger generatePositiveSerial() {
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        bytes[0] &= 0x7F;
        if (bytes[0] == 0) bytes[0] = 0x01;
        return new BigInteger(1, bytes);
    }

    private static boolean isLeafCompliant(X509Certificate serverX509, X509Certificate caX509,
                                           Key serverKey, String localIp) {
        if (serverX509 == null || caX509 == null) return false;
        try {
            serverX509.verify(caX509.getPublicKey());
        } catch (Exception e) {
            return false;
        }
        if (!serverX509.getIssuerX500Principal().equals(caX509.getSubjectX500Principal())) {
            return false;
        }
        if (!isPrivateKeyMatchingCertQuietly(serverKey, serverX509)) {
            return false;
        }
        try {
            List<String> eku = serverX509.getExtendedKeyUsage();
            if (eku == null || !eku.contains("1.3.6.1.5.5.7.3.1") || eku.contains("1.3.6.1.5.5.7.3.2")) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        List<String> sans = extractSanStrings(serverX509);
        return (localIp == null || localIp.trim().isEmpty() || "127.0.0.1".equals(localIp.trim()) || sans.contains(localIp.trim()));
    }

    /**
     * Carica o genera i certificati TLS a bordo TV garantendo SAN aggiornati,
     * rinnovo sicuro anche di certificati scaduti (senza sostituire la Root CA)
     * e blocco fail-closed quando l'orologio di sistema non è attendibile (es. RTC pre-NTP).
     */
    public synchronized TlsInfo getOrGenerateTlsInfo(Context context, String localIp) {
        if (context != null && sAppContext == null) {
            sAppContext = context.getApplicationContext();
        }
        Context effectiveCtx = (context != null) ? context : sAppContext;

        File filesDir = (effectiveCtx != null) ? effectiveCtx.getFilesDir() : new File(".");
        File ksFile = new File(filesDir, KEYSTORE_FILE_NAME);
        File ksBakFile = new File(filesDir, KEYSTORE_BAK_FILE_NAME);
        File passFile = new File(filesDir, PASSWORD_FILE_NAME);
        File caPemFile = new File(filesDir, CA_PEM_FILE_NAME);
        File caCrtFile = new File(filesDir, CA_CERT_FILE_NAME);
        File caKeyFile = new File(filesDir, CA_KEY_FILE_NAME);

        long now = sClockProvider.currentTimeMillis();

        if (cachedTlsInfo != null && cachedTlsInfo.keystoreFile != null && cachedTlsInfo.keystoreFile.exists()) {
            boolean ipValid = (localIp == null || localIp.trim().isEmpty() || "127.0.0.1".equals(localIp.trim()) ||
                               (cachedTlsInfo.serverSanList != null && cachedTlsInfo.serverSanList.contains(localIp.trim())));
            ClockTrustResult cacheClock = assessClockTrust(now, null, filesDir, false);
            if (ipValid && cacheClock.trusted && now < (cachedTlsInfo.notAfterMs - RENEWAL_MARGIN_MS)) {
                return cachedTlsInfo;
            }
            Log.i(TAG, "Cache TLS invalidata (ipValid=" + ipValid + ", clockTrusted=" + cacheClock.trusted
                    + ", reason=" + cacheClock.reason + "). Riesame keystore...");
        }

        boolean identityFilesExist = (ksFile.exists() || ksBakFile.exists() || passFile.exists() || caPemFile.exists() || caKeyFile.exists());

        // Auto-Recovery preventivo: se ksFile è assente o vuoto ma esiste ksBakFile valido, ripristina da .bak
        if ((!ksFile.exists() || ksFile.length() == 0) && ksBakFile.exists() && ksBakFile.length() > 0 && passFile.exists() && passFile.length() > 0) {
            try {
                char[] password = readPasswordFromFile(passFile);
                if (password != null && password.length > 0) {
                    KeyStore testKs = KeyStore.getInstance("PKCS12");
                    try (FileInputStream fisBak = new FileInputStream(ksBakFile)) {
                        testKs.load(fisBak, password);
                    }
                    if (testKs.getCertificate("akai_ca") != null && testKs.getCertificate("akai_server") != null) {
                        Log.w(TAG, "Keystore primario assente o vuoto: ripristino automatico preventivo da backup .bak...");
                        Files.copy(ksBakFile.toPath(), ksFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        ksFile.setReadable(false, false);
                        ksFile.setReadable(true, true);
                        ksFile.setWritable(false, false);
                        ksFile.setWritable(true, true);
                    }
                }
            } catch (Exception bakRecoveryEx) {
                Log.w(TAG, "Auto-recovery preventivo da .bak fallito: " + bakRecoveryEx.getMessage());
            }
        }

        // Se già presenti, carica dallo storage privato e verifica integrità Root CA + scadenza certificato server
        if (ksFile.exists() && passFile.exists() && caPemFile.exists() && ksFile.length() > 0 && passFile.length() > 0) {
            try {
                char[] password = readPasswordFromFile(passFile);
                if (password != null && password.length > 0) {
                    KeyStore ks = KeyStore.getInstance("PKCS12");
                    try (FileInputStream fis = new FileInputStream(ksFile)) {
                        ks.load(fis, password);
                    } catch (Exception loadEx) {
                        // Se ksFile è corrotto (es. crash o scrittura interrotta), tenta ripristino trasparente da .bak
                        if (ksBakFile.exists() && ksBakFile.length() > 0) {
                            Log.w(TAG, "Keystore primario non leggibile (" + loadEx.getMessage() + "), ripristino trasparente da backup .bak...");
                            try (FileInputStream fisBak = new FileInputStream(ksBakFile)) {
                                ks = KeyStore.getInstance("PKCS12");
                                ks.load(fisBak, password);
                            }
                            Files.copy(ksBakFile.toPath(), ksFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            ksFile.setReadable(false, false);
                            ksFile.setReadable(true, true);
                            ksFile.setWritable(false, false);
                            ksFile.setWritable(true, true);
                        } else {
                            throw loadEx;
                        }
                    }
                    Certificate sCert = ks.getCertificate("akai_server");
                    Certificate cCert = ks.getCertificate("akai_ca");
                    if (sCert instanceof X509Certificate && cCert instanceof X509Certificate) {
                        X509Certificate serverX509 = (X509Certificate) sCert;
                        X509Certificate caX509 = (X509Certificate) cCert;

                        // Verifica integrità crittografica e coerenza della Root CA esistente
                        try {
                            verifyCaCertificateIntegrity(caX509, caPemFile, caCrtFile);
                        } catch (Exception caEx) {
                            Log.e(TAG, "Fail-closed: verifica Root CA fallita (" + caEx.getMessage() + "). Rifiuto rigenerazione automatica.");
                            throw new IllegalStateException("Root CA esistente non valida o incoerente (" + caEx.getMessage() + "). Rifiuto rigenerazione automatica per proteggere il trust store.", caEx);
                        }

                        Key serverKey = null;
                        try {
                            serverKey = ks.getKey("akai_server", password);
                        } catch (Exception keyEx) {
                            Log.w(TAG, "Lettura chiave privata akai_server fallita: " + keyEx.getMessage());
                        }

                        String caFp = computeSha256Fingerprint(caX509);
                        String caPem = readStringFromFile(caPemFile);
                        List<String> sans = extractSanStrings(serverX509);

                        boolean leafSignedAndMatched = false;
                        try {
                            serverX509.verify(caX509.getPublicKey());
                            leafSignedAndMatched = serverX509.getIssuerX500Principal().equals(caX509.getSubjectX500Principal())
                                    && isPrivateKeyMatchingCertQuietly(serverKey, serverX509);
                        } catch (Exception ignored) {
                            leafSignedAndMatched = false;
                        }
                        boolean ekuValid = false;
                        try {
                            List<String> eku = serverX509.getExtendedKeyUsage();
                            ekuValid = (eku != null && eku.contains("1.3.6.1.5.5.7.3.1") && !eku.contains("1.3.6.1.5.5.7.3.2"));
                        } catch (Exception ignored) {
                            ekuValid = false;
                        }
                        boolean ipValid = (localIp == null || localIp.trim().isEmpty() || "127.0.0.1".equals(localIp.trim()) || sans.contains(localIp.trim()));
                        boolean withinRenewalWindow = (now >= serverX509.getNotBefore().getTime())
                                && (now < (serverX509.getNotAfter().getTime() - RENEWAL_MARGIN_MS));
                        boolean notExpired = (now >= serverX509.getNotBefore().getTime())
                                && (now <= serverX509.getNotAfter().getTime());

                        ClockTrustResult localClock = assessClockTrust(now, caX509, filesDir, false);

                        // 1. Percorso normale idempotente: certificato valido, firmato dalla CA e conforme
                        if (leafSignedAndMatched && ekuValid && ipValid && withinRenewalWindow && localClock.trusted) {
                            updateClockHighWaterMark(filesDir, now);
                            cachedTlsInfo = new TlsInfo(caFp, caPem, sans, serverX509.getNotAfter().getTime(), ksFile, password);
                            Log.i(TAG, "Keystore TLS caricato con successo. CA Fingerprint: " + caFp);
                            return cachedTlsInfo;
                        }

                        // 2. Il certificato richiede rinnovo (scaduto, in scadenza, notBefore nel futuro, IP mutato, EKU mancante o firma foglia invalida)
                        //    Verifica OBBLIGATORIA di attendibilità orologio (incluso probe NTP) prima di toccare il keystore su disco.
                        ClockTrustResult renewalClock = assessClockTrust(now, caX509, filesDir, true);
                        if (!renewalClock.trusted) {
                            long refFloor = Math.max(MIN_TRUSTED_EPOCH_MS, readClockHighWaterMark(filesDir, caX509));
                            boolean caStillValidAtRef = (refFloor < (caX509.getNotAfter().getTime() - MIN_LEAF_VALIDITY_MS));
                            boolean certIntactForRefFloor = leafSignedAndMatched && ekuValid && caStillValidAtRef
                                    && (serverX509.getNotAfter().getTime() > refFloor);
                            if (certIntactForRefFloor && !"CA_EXPIRED_OR_CLOCK_FUTURE".equals(renewalClock.reason)) {
                                // Tipico caso boot RTC pre-NTP (es. 2020-11-16) con certificato 2026-2027 valido:
                                // conserviamo il keystore esistente SENZA sovrascriverlo e SENZA caching in RAM.
                                Log.w(TAG, "Orologio TV non attendibile (" + renewalClock.reason
                                        + "): rinnovo TLS sospeso, keystore esistente preservato intatto.");
                                return new TlsInfo(caFp, caPem, sans, serverX509.getNotAfter().getTime(), ksFile, password);
                            }
                            Log.e(TAG, "Fail-closed: impossibile rinnovare certificato server (" + renewalClock.reason
                                    + "). Rifiuto rigenerazione automatica.");
                            throw new IllegalStateException("Orologio non attendibile (" + renewalClock.reason
                                    + ") o Root CA non valida: impossibile rinnovare certificato server. Rifiuto rigenerazione automatica per proteggere il trust store.");
                        }

                        // 3. Orologio attendibile: rinnovo del solo certificato foglia preservando la Root CA originale
                        Log.i(TAG, "Rinnovo certificato server con Root CA esistente (expired=" + !notExpired
                                + ", ipValid=" + ipValid + ", ekuValid=" + ekuValid
                                + ", leafValid=" + leafSignedAndMatched + ", localIp=" + localIp + ")...");

                        if (!caKeyFile.exists() || caKeyFile.length() == 0) {
                            if (leafSignedAndMatched && notExpired) {
                                Log.e(TAG, "ca_key.der mancante per il rinnovo SAN/EKU. Fail-closed: conservazione certificato e Root CA esistente.");
                                cachedTlsInfo = new TlsInfo(caFp, caPem, sans, serverX509.getNotAfter().getTime(), ksFile, password);
                                return cachedTlsInfo;
                            }
                            Log.e(TAG, "Fail-closed: ca_key.der mancante e certificato server scaduto o invalido. Rifiuto rigenerazione automatica.");
                            throw new IllegalStateException("ca_key.der mancante e certificato server scaduto/invalido. Rifiuto rigenerazione automatica per proteggere il trust store.");
                        }

                        try {
                            byte[] keyBytes = Files.readAllBytes(caKeyFile.toPath());
                            if (keyBytes.length == 0) throw new IOException("CA key file empty");
                            KeyFactory kf = KeyFactory.getInstance("RSA");
                            PrivateKey caPrivKey = kf.generatePrivate(new PKCS8EncodedKeySpec(keyBytes));

                            // Verifica crittografica che ca_key.der corrisponda esattamente alla Root CA conservata
                            verifyPrivateKeyMatchesPublicKey(caPrivKey, caX509.getPublicKey(), "CA");

                            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                            kpg.initialize(2048, new SecureRandom());
                            KeyPair serverPair = kpg.generateKeyPair();

                            long nbMs = Math.max(now - 60000L, caX509.getNotBefore().getTime());
                            long naMs = Math.min(now + (1000L * 60 * 60 * 24 * 365L), caX509.getNotAfter().getTime());
                            if (naMs <= now || (naMs - nbMs) < MIN_LEAF_VALIDITY_MS) {
                                throw new IllegalStateException("Finestra residua Root CA insufficiente per emettere un nuovo certificato server.");
                            }
                            Date notBefore = new Date(nbMs);
                            Date notAfterServer = new Date(naMs);

                            List<String> dnsList = Arrays.asList("akai-tv.local", "localhost", "akai.local", "akai-jarvis.lan");
                            List<String> ipList = new ArrayList<>(Arrays.asList("127.0.0.1"));
                            if (localIp != null && !localIp.trim().isEmpty() && !"127.0.0.1".equals(localIp.trim()) && !ipList.contains(localIp.trim())) {
                                ipList.add(localIp.trim());
                            }

                            X509Certificate serverCert = generateCertificate(
                                SERVER_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                                serverPair.getPublic(),
                                CA_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                                caPrivKey,
                                notBefore, notAfterServer,
                                generatePositiveSerial(),
                                false, dnsList, ipList
                            );

                            // Verifica completa del nuovo certificato foglia prima di costruire/salvare il nuovo keystore
                            verifyServerCertChainAndAttributes(serverCert, serverPair.getPrivate(), caX509, localIp, now);

                            KeyStore newKs = KeyStore.getInstance("PKCS12");
                            newKs.load(null, password);
                            newKs.setCertificateEntry("akai_ca", caX509);
                            newKs.setKeyEntry("akai_server", serverPair.getPrivate(), password, new Certificate[]{serverCert, caX509});

                            saveKeystoreSafely(newKs, ksFile, password);
                            updateClockHighWaterMark(filesDir, now);

                            List<String> allSans = new ArrayList<>();
                            allSans.addAll(dnsList);
                            allSans.addAll(ipList);

                            cachedTlsInfo = new TlsInfo(caFp, caPem, allSans, notAfterServer.getTime(), ksFile, password);
                            Log.i(TAG, "Certificato Server rinnovato con successo per IP " + localIp + " preservando la Root CA (Fingerprint invariata: " + caFp + ")");
                            return cachedTlsInfo;
                        } catch (Exception renewalEx) {
                            Log.e(TAG, "Fallimento rinnovo con Root CA esistente: " + renewalEx.getMessage() + ". Fail-closed: Root CA e keystore precedente preservati.");
                            if (cachedTlsInfo != null) {
                                return cachedTlsInfo;
                            }
                            throw new IllegalStateException("Impossibile rinnovare certificato server mantenendo la Root CA: " + renewalEx.getMessage() + ". Rifiuto rigenerazione automatica.", renewalEx);
                        }
                    }
                }
            } catch (Exception e) {
                if (e instanceof IllegalStateException) throw (IllegalStateException) e;
                Log.w(TAG, "Errore caricamento keystore esistente (" + e.getMessage() + ").");
                if (cachedTlsInfo != null) return cachedTlsInfo;
            }
        }

        // Fail-Closed: se esistono già tracce di identità precedente, è VIETATA qualsiasi rigenerazione automatica
        if (identityFilesExist) {
            Log.e(TAG, "Fail-closed: Tracce di identità TLS preesistenti rilevate ma incomplete. Rifiuto rigenerazione automatica di una nuova Root CA.");
            if (cachedTlsInfo != null) return cachedTlsInfo;
            throw new IllegalStateException("Materiale crittografico TLS preesistente non rinnovabile. Rifiuto rigenerazione automatica per proteggere il trust store.");
        }

        // Generazione on-device ex-novo: consentita SOLO con orologio di sistema attendibile
        ClockTrustResult initClock = assessClockTrust(now, null, filesDir, true);
        if (!initClock.trusted) {
            Log.e(TAG, "Fail-closed: orologio non attendibile (" + initClock.reason + "). Generazione iniziale Root CA sospesa.");
            throw new IllegalStateException("Orologio non attendibile (" + initClock.reason
                    + "): generazione Root CA TLS sospesa in attesa di sincronizzazione NTP. Rifiuto rigenerazione automatica.");
        }

        try {
            Log.i(TAG, "Generazione on-device di nuova Root CA e Certificato Server SAN...");
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, new SecureRandom());

            KeyPair caPair = kpg.generateKeyPair();
            KeyPair serverPair = kpg.generateKeyPair();

            Date notBefore = new Date(now - 60000); // 1 minuto nel passato per clock skew tollerance
            Date notAfterCa = new Date(now + 1000L * 60 * 60 * 24 * 365 * 3); // 3 anni per CA
            Date notAfterServer = new Date(now + 1000L * 60 * 60 * 24 * 365); // 1 anno per Server

            // 1. Root CA locale autofirmata
            X509Certificate caCert = generateCertificate(
                CA_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                caPair.getPublic(),
                CA_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                caPair.getPrivate(),
                notBefore, notAfterCa,
                BigInteger.valueOf(1),
                true, null, null
            );

            // 2. Server Certificate con SAN completi
            List<String> dnsList = Arrays.asList("akai-tv.local", "localhost", "akai.local", "akai-jarvis.lan");
            List<String> ipList = new ArrayList<>(Arrays.asList("127.0.0.1"));
            if (localIp != null && !localIp.trim().isEmpty() && !"127.0.0.1".equals(localIp.trim()) && !ipList.contains(localIp.trim())) {
                ipList.add(localIp.trim());
            }

            X509Certificate serverCert = generateCertificate(
                SERVER_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                serverPair.getPublic(),
                CA_COMMON_NAME, CA_ORGANIZATION, CA_COUNTRY,
                caPair.getPrivate(),
                notBefore, notAfterServer,
                BigInteger.valueOf(2),
                false, dnsList, ipList
            );

            verifyServerCertChainAndAttributes(serverCert, serverPair.getPrivate(), caCert, localIp, now);

            // Calcolo impronta SHA-256 della CA
            String caFingerprint = computeSha256Fingerprint(caCert);
            String caPem = toPem(caCert);

            // Generazione password casuale sicura a 256-bit (32 caratteri hex)
            byte[] pwdBytes = new byte[16];
            new SecureRandom().nextBytes(pwdBytes);
            StringBuilder pwdSb = new StringBuilder();
            for (byte b : pwdBytes) pwdSb.append(String.format("%02x", b));
            char[] password = pwdSb.toString().toCharArray();

            // Salvataggio sicuro nel Keystore PKCS#12
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, password);
            ks.setCertificateEntry("akai_ca", caCert);
            ks.setKeyEntry("akai_server", serverPair.getPrivate(), password, new Certificate[]{serverCert, caCert});

            saveKeystoreSafely(ks, ksFile, password);

            writeStringToFile(passFile, new String(password));
            passFile.setReadable(false, false);
            passFile.setReadable(true, true);
            passFile.setWritable(false, false);
            passFile.setWritable(true, true);

            writeStringToFile(caPemFile, caPem);

            caKeyFile = new File(filesDir, CA_KEY_FILE_NAME);
            try (FileOutputStream fosKey = new FileOutputStream(caKeyFile)) {
                fosKey.write(caPair.getPrivate().getEncoded());
                fosKey.flush();
                fosKey.getFD().sync();
            }
            // Protezione stringente Root CA Private Key: accessibile solo dall'UID dell'app
            caKeyFile.setReadable(false, false);
            caKeyFile.setReadable(true, true);
            caKeyFile.setWritable(false, false);
            caKeyFile.setWritable(true, true);

            writeStringToFile(caCrtFile, caPem);
            updateClockHighWaterMark(filesDir, now);

            List<String> allSans = new ArrayList<>();
            allSans.addAll(dnsList);
            allSans.addAll(ipList);

            cachedTlsInfo = new TlsInfo(caFingerprint, caPem, allSans, notAfterServer.getTime(), ksFile, password);
            Log.i(TAG, "Nuova Root CA creata con successo. Impronta CA SHA-256: " + caFingerprint);
            return cachedTlsInfo;
        } catch (Exception e) {
            Log.e(TAG, "Fallimento critico nella generazione TLS on-device: " + e.getMessage(), e);
            return null;
        }
    }

    public synchronized SSLContext createSSLContext(Context context, String localIp) {
        TlsInfo info = getOrGenerateTlsInfo(context, localIp);
        if (info == null || info.keystoreFile == null || !info.keystoreFile.exists()) {
            Log.e(TAG, "Impossibile creare SSLContext: TlsInfo non disponibile");
            return null;
        }
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (FileInputStream fis = new FileInputStream(info.keystoreFile)) {
                ks.load(fis, info.keyPassword);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, info.keyPassword);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(kmf.getKeyManagers(), null, new SecureRandom());
            return sslContext;
        } catch (Exception e) {
            Log.e(TAG, "Errore inizializzazione SSLContext da PKCS12: " + e.getMessage(), e);
            return null;
        }
    }

    public static String computeSha256Fingerprint(X509Certificate cert) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(cert.getEncoded());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < digest.length; i++) {
            if (i > 0) sb.append(":");
            sb.append(String.format("%02X", digest[i]));
        }
        return sb.toString();
    }

    public static String toPem(X509Certificate cert) throws Exception {
        byte[] enc = cert.getEncoded();
        String b64 = Base64.encodeToString(enc, Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder();
        sb.append("-----BEGIN CERTIFICATE-----\n");
        int idx = 0;
        while (idx < b64.length()) {
            int end = Math.min(idx + 64, b64.length());
            sb.append(b64.substring(idx, end)).append("\n");
            idx = end;
        }
        sb.append("-----END CERTIFICATE-----\n");
        return sb.toString();
    }

    private static List<String> extractSanStrings(X509Certificate cert) {
        List<String> res = new ArrayList<>();
        try {
            if (cert.getSubjectAlternativeNames() != null) {
                for (List<?> item : cert.getSubjectAlternativeNames()) {
                    if (item != null && item.size() >= 2) {
                        res.add(String.valueOf(item.get(1)));
                    }
                }
            }
        } catch (Exception ignored) {}
        return res;
    }

    private static char[] readPasswordFromFile(File file) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            return (line != null) ? line.trim().toCharArray() : null;
        }
    }

    private static String readStringFromFile(File file) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = reader.readLine()) != null) {
                sb.append(l).append("\n");
            }
            return sb.toString();
        }
    }

    public static void saveKeystoreSafely(KeyStore ks, File targetFile, char[] password) throws Exception {
        File parentDir = targetFile.getParentFile();
        if (parentDir == null) parentDir = new File(".");
        File tmpFile = new File(parentDir, targetFile.getName() + ".tmp");
        File bakFile = new File(parentDir, targetFile.getName() + ".bak");
        File bakTmpFile = new File(parentDir, bakFile.getName() + ".tmp");

        if (tmpFile.exists()) {
            tmpFile.delete();
        }
        if (bakTmpFile.exists()) {
            bakTmpFile.delete();
        }

        // 1. Scrittura su file temporaneo nello stesso filesystem privato con flush ed fsync obbligatorio
        try {
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                ks.store(fos, password);
                fos.flush();
                fos.getFD().sync();
            }
        } catch (Exception writeEx) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
            throw writeEx;
        }
        tmpFile.setReadable(false, false);
        tmpFile.setReadable(true, true);
        tmpFile.setWritable(false, false);
        tmpFile.setWritable(true, true);

        // 2. Riapertura e verifica rigorosa dell'integrità crittografica del keystore temporaneo
        try {
            KeyStore verifyKs = KeyStore.getInstance("PKCS12");
            try (FileInputStream fis = new FileInputStream(tmpFile)) {
                verifyKs.load(fis, password);
            }
            Certificate caObj = verifyKs.getCertificate("akai_ca");
            Certificate srvObj = verifyKs.getCertificate("akai_server");
            if (!(caObj instanceof X509Certificate) || !(srvObj instanceof X509Certificate)) {
                throw new IOException("Verifica fallita: certificati X.509 mancanti nel keystore PKCS12 temporaneo.");
            }
            if (!verifyKs.isKeyEntry("akai_server")) {
                throw new IOException("Verifica fallita: chiave privata akai_server assente nel keystore PKCS12 temporaneo.");
            }
            X509Certificate newCa = (X509Certificate) caObj;
            X509Certificate newSrv = (X509Certificate) srvObj;
            Key newSrvKey = verifyKs.getKey("akai_server", password);
            if (!(newSrvKey instanceof PrivateKey)) {
                throw new IOException("Verifica fallita: chiave privata akai_server non leggibile nel keystore temporaneo.");
            }
            verifyPrivateKeyMatchesPublicKey((PrivateKey) newSrvKey, newSrv.getPublicKey(), "SERVER");
            Certificate[] chain = verifyKs.getCertificateChain("akai_server");
            if (chain == null || chain.length < 2) {
                throw new IOException("Verifica fallita: catena akai_server incompleta nel keystore temporaneo.");
            }
            newSrv.verify(newCa.getPublicKey());

            // Invarianza Root CA: se esiste già un keystore valido o ca.pem, rifiuta la sostituzione silenziosa della CA
            if (targetFile.exists() && targetFile.length() > 0) {
                X509Certificate existingCa = null;
                try {
                    KeyStore oldKs = KeyStore.getInstance("PKCS12");
                    try (FileInputStream oldFis = new FileInputStream(targetFile)) {
                        oldKs.load(oldFis, password);
                    }
                    Certificate oldCaObj = oldKs.getCertificate("akai_ca");
                    if (oldCaObj instanceof X509Certificate) {
                        existingCa = (X509Certificate) oldCaObj;
                    }
                } catch (Exception ignored) {
                    existingCa = null;
                }
                if (existingCa == null) {
                    File caPemDisk = new File(parentDir, CA_PEM_FILE_NAME);
                    if (caPemDisk.exists() && caPemDisk.length() > 0) {
                        try {
                            existingCa = parseCertFromPemFile(caPemDisk);
                        } catch (Exception ignored) {}
                    }
                }
                if (existingCa != null && !Arrays.equals(existingCa.getEncoded(), newCa.getEncoded())) {
                    throw new IOException("ROOT_CA_MISMATCH: rifiuto sostituzione Root CA esistente nel keystore.");
                }
            }
        } catch (Exception verifyEx) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
            throw verifyEx;
        }

        // 3. Conservazione copia di backup atomica della versione precedente verificata (.bak)
        // BLOCCO FAIL-CLOSED: se la copia .bak fallisce, interrompi categoricamente prima dello swap!
        if (targetFile.exists() && targetFile.length() > 0) {
            try {
                try (FileInputStream srcFis = new FileInputStream(targetFile);
                     FileOutputStream bakFos = new FileOutputStream(bakTmpFile)) {
                    byte[] copyBuf = new byte[4096];
                    int n;
                    while ((n = srcFis.read(copyBuf)) != -1) {
                        bakFos.write(copyBuf, 0, n);
                    }
                    bakFos.flush();
                    bakFos.getFD().sync();
                }
                if (!bakTmpFile.exists() || bakTmpFile.length() != targetFile.length()) {
                    throw new IOException("Dimensione backup temporaneo .bak.tmp non corrispondente.");
                }
                try {
                    Files.move(bakTmpFile.toPath(), bakFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception atomicBakEx) {
                    Files.move(bakTmpFile.toPath(), bakFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                bakFile.setReadable(false, false);
                bakFile.setReadable(true, true);
                bakFile.setWritable(false, false);
                bakFile.setWritable(true, true);
            } catch (Exception bakEx) {
                try { if (bakTmpFile.exists()) bakTmpFile.delete(); } catch (Exception ignored) {}
                try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
                throw new IOException("Creazione backup .bak fallita prima dello swap atomico: " + bakEx.getMessage(), bakEx);
            }
            if (!bakFile.exists() || bakFile.length() != targetFile.length()) {
                try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
                throw new IOException("Verifica integrità backup .bak fallita: dimensione non corrispondente prima dello swap atomico.");
            }
        }

        // 4. Sostituzione atomica del file di destinazione (ATOMIC_MOVE con fallback verificato)
        try {
            Runnable hook = sSaveHookBeforeSwapForTest;
            if (hook != null) {
                hook.run();
            }
            try {
                Files.move(tmpFile.toPath(), targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicEx) {
                Files.move(tmpFile.toPath(), targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (RuntimeException swapRuntimeEx) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
            throw swapRuntimeEx;
        } catch (Exception swapEx) {
            try { if (tmpFile.exists()) tmpFile.delete(); } catch (Exception ignored) {}
            throw swapEx;
        }
        if (!targetFile.exists() || targetFile.length() == 0) {
            if (bakFile.exists() && bakFile.length() > 0) {
                Files.copy(bakFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            throw new IOException("Sostituzione keystore fallita: targetFile non presente o vuoto post-move.");
        }
        targetFile.setReadable(false, false);
        targetFile.setReadable(true, true);
        targetFile.setWritable(false, false);
        targetFile.setWritable(true, true);
    }

    private static void writeStringToFile(File file, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    // =========================================================================
    // ENCODER DER / ASN.1 PURO JAVA PER X.509 v3 (Zero Dipendenze Esterne)
    // =========================================================================

    private static byte[] encodeLength(int length) {
        if (length < 128) {
            return new byte[]{(byte) length};
        } else if (length < 256) {
            return new byte[]{(byte) 0x81, (byte) length};
        } else {
            return new byte[]{(byte) 0x82, (byte) (length >> 8), (byte) (length & 0xFF)};
        }
    }

    private static byte[] derSequence(byte[]... items) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] item : items) {
            if (item != null) baos.write(item);
        }
        byte[] payload = baos.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x30);
        out.write(encodeLength(payload.length));
        out.write(payload);
        return out.toByteArray();
    }

    private static byte[] derSet(byte[]... items) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] item : items) {
            if (item != null) baos.write(item);
        }
        byte[] payload = baos.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x31);
        out.write(encodeLength(payload.length));
        out.write(payload);
        return out.toByteArray();
    }

    private static byte[] derInteger(BigInteger val) throws IOException {
        byte[] bytes = val.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x02);
        out.write(encodeLength(bytes.length));
        out.write(bytes);
        return out.toByteArray();
    }

    private static byte[] derBitString(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x03);
        out.write(encodeLength(bytes.length + 1));
        out.write(0x00); // 0 bit inutilizzati
        out.write(bytes);
        return out.toByteArray();
    }

    private static byte[] derOctetString(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x04);
        out.write(encodeLength(bytes.length));
        out.write(bytes);
        return out.toByteArray();
    }

    private static byte[] derUtcTime(Date date) throws IOException {
        SimpleDateFormat sdf = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        byte[] bytes = sdf.format(date).getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x17);
        out.write(encodeLength(bytes.length));
        out.write(bytes);
        return out.toByteArray();
    }

    private static byte[] derRsaSha256AlgId() {
        // OID 1.2.840.113549.1.1.11 con parametro NULL
        return new byte[]{
            0x30, 0x0D,
            0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B,
            0x05, 0x00
        };
    }

    private static byte[] derName(String cn, String org, String country) throws IOException {
        List<byte[]> rdns = new ArrayList<>();
        if (country != null) {
            byte[] attr = derSequence(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x06},
                derString(0x13, country) // PrintableString
            );
            rdns.add(derSet(attr));
        }
        if (org != null) {
            byte[] attr = derSequence(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x0A},
                derString(0x0C, org) // UTF8String
            );
            rdns.add(derSet(attr));
        }
        if (cn != null) {
            byte[] attr = derSequence(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x03},
                derString(0x0C, cn) // UTF8String
            );
            rdns.add(derSet(attr));
        }
        return derSequence(rdns.toArray(new byte[0][]));
    }

    private static byte[] derString(int tag, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        out.write(encodeLength(bytes.length));
        out.write(bytes);
        return out.toByteArray();
    }

    private static byte[] buildSanExtension(List<String> dnsNames, List<String> ipAddresses) throws IOException {
        ByteArrayOutputStream names = new ByteArrayOutputStream();
        if (dnsNames != null) {
            for (String dns : dnsNames) {
                byte[] b = dns.getBytes(StandardCharsets.US_ASCII);
                names.write((byte) 0x82); // [2] dNSName
                names.write(encodeLength(b.length));
                names.write(b);
            }
        }
        if (ipAddresses != null) {
            for (String ip : ipAddresses) {
                try {
                    byte[] b = InetAddress.getByName(ip).getAddress();
                    names.write((byte) 0x87); // [7] iPAddress
                    names.write(encodeLength(b.length));
                    names.write(b);
                } catch (Exception ignored) {}
            }
        }
        byte[] sanSeq = derSequence(names.toByteArray());
        byte[] extOid = new byte[]{0x06, 0x03, 0x55, 0x1D, 0x11}; // 2.5.29.17
        return derSequence(extOid, derOctetString(sanSeq));
    }

    private static byte[] buildBasicConstraints(boolean isCa) throws IOException {
        byte[] extOid = new byte[]{0x06, 0x03, 0x55, 0x1D, 0x13}; // 2.5.29.19
        byte[] valSeq = isCa ? derSequence(new byte[]{0x01, 0x01, (byte) 0xFF}) : derSequence();
        if (isCa) {
            return derSequence(extOid, new byte[]{0x01, 0x01, (byte) 0xFF}, derOctetString(valSeq)); // critical=true
        }
        return derSequence(extOid, derOctetString(valSeq));
    }

    private static byte[] buildKeyUsage(boolean isCa) throws IOException {
        byte[] extOid = new byte[]{0x06, 0x03, 0x55, 0x1D, 0x0F}; // 2.5.29.15
        if (isCa) {
            // keyCertSign (5), cRLSign (6) -> 00000110 in byte 0 = 0x06 con 1 bit inutilizzato (critical=true RFC 5280)
            byte[] bitString = new byte[]{0x03, 0x02, 0x01, 0x06};
            return derSequence(extOid, new byte[]{0x01, 0x01, (byte) 0xFF}, derOctetString(bitString));
        } else {
            // digitalSignature (0), keyEncipherment (2) -> 10100000 = 0xA0 con 5 bit inutilizzati
            byte[] bitString = new byte[]{0x03, 0x02, 0x05, (byte) 0xA0};
            return derSequence(extOid, new byte[]{0x01, 0x01, (byte) 0xFF}, derOctetString(bitString));
        }
    }

    private static byte[] buildExtendedKeyUsage() throws IOException {
        byte[] extOid = new byte[]{0x06, 0x03, 0x55, 0x1D, 0x25}; // 2.5.29.37
        // id-kp-serverAuth (1.3.6.1.5.5.7.3.1) obbligatorio per conformità Apple iOS 13+ / RFC 5280
        byte[] serverAuthOid = new byte[]{0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01};
        byte[] ekuSeq = derSequence(serverAuthOid);
        return derSequence(extOid, derOctetString(ekuSeq));
    }

    public static X509Certificate generateCertificate(
            String subjectCn, String subjectOrg, String subjectCountry,
            PublicKey subjectPub,
            String issuerCn, String issuerOrg, String issuerCountry,
            PrivateKey issuerPriv,
            Date notBefore, Date notAfter,
            BigInteger serial,
            boolean isCa,
            List<String> dnsNames, List<String> ipAddresses) throws Exception {

        byte[] version = new byte[]{(byte) 0xA0, 0x03, 0x02, 0x01, 0x02}; // v3
        byte[] serialDer = derInteger(serial);
        byte[] algId = derRsaSha256AlgId();
        byte[] issuer = derName(issuerCn, issuerOrg, issuerCountry);
        byte[] validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter));
        byte[] subject = derName(subjectCn, subjectOrg, subjectCountry);
        byte[] spki = subjectPub.getEncoded();

        List<byte[]> extList = new ArrayList<>();
        extList.add(buildBasicConstraints(isCa));
        extList.add(buildKeyUsage(isCa));
        if (!isCa) {
            extList.add(buildExtendedKeyUsage());
            if (dnsNames != null || ipAddresses != null) {
                extList.add(buildSanExtension(dnsNames, ipAddresses));
            }
        }
        byte[] extsSeq = derSequence(extList.toArray(new byte[0][]));
        ByteArrayOutputStream extsTagOut = new ByteArrayOutputStream();
        extsTagOut.write((byte) 0xA3);
        extsTagOut.write(encodeLength(extsSeq.length));
        extsTagOut.write(extsSeq);
        byte[] extsExplicit = extsTagOut.toByteArray();

        byte[] tbs = derSequence(version, serialDer, algId, issuer, validity, subject, spki, extsExplicit);

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(issuerPriv);
        sig.update(tbs);
        byte[] signatureBytes = sig.sign();
        byte[] sigBitString = derBitString(signatureBytes);

        byte[] certDer = derSequence(tbs, algId, sigBitString);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
    }
}
