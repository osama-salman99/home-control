package work.osmosis.homecontrol.notify;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Notifications straight to the home-screen app, through the phone's own push service (Apple's, for an iPhone),
 * with no app in between. The standard Web Push protocol with only the JDK: each message is
 * encrypted for the phone (RFC 8291), so the push service carries it without being able to read it, and signed
 * with this service's key (VAPID, RFC 8292), which the phone checks against the key it signed up with.
 *
 * <p>The key pair is made on first use and kept in a small file next to the jar, with the phones it belongs to.
 * Both copies of the app share that folder, and the file is read again each time, so whichever copy answers the
 * phone or sends a notification sees the same key and the same phones.
 */
@Component
public class WebPush {

    private static final Logger log = LoggerFactory.getLogger(WebPush.class);

    /** Only the push services of real phones and browsers: the server posts to whatever address is stored. */
    static final Set<String> PUSH_HOSTS = Set.of(".push.apple.com", ".googleapis.com", ".mozilla.com", ".notify.windows.com");

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder UNB64 = Base64.getUrlDecoder();

    /** One phone that asked for notifications: where to send them, and the keys to encrypt them for it. */
    public record Phone(String endpoint, String p256dh, String auth) {
    }

    /** What the file holds: the signing key's two halves, and the phones signed up with it. */
    record Store(String privateKey, String publicKey, List<Phone> phones) {
    }

    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final SecureRandom random = new SecureRandom();
    /** What is kept when there is no file, as in the tests. */
    private Store memory;

    public WebPush(@Value("${home.push.file:data/push.json}") String file) {
        this.file = file.isBlank() ? null : Path.of(file);
    }

    /** The public half of the signing key, as the page hands it to the phone when it signs up. */
    public synchronized String publicKey() {
        return key().publicKey();
    }

    /** False when the address is not a push service's, so nothing is stored that the server would post to blindly. */
    public static boolean isPushService(String endpoint) {
        try {
            URI u = URI.create(endpoint);
            String host = u.getHost();
            return "https".equals(u.getScheme()) && host != null && PUSH_HOSTS.stream().anyMatch(host::endsWith);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Keeps a phone, replacing itself if it signed up before. True when it is new, or its keys changed. */
    public synchronized boolean subscribe(Phone phone) {
        Store s = key();
        List<Phone> phones = new ArrayList<>(s.phones());
        boolean fresh = !phones.contains(phone);
        phones.removeIf(p -> p.endpoint().equals(phone.endpoint()));
        phones.add(phone);
        write(new Store(s.privateKey(), s.publicKey(), phones));
        return fresh;
    }

    /**
     * Sends to every phone that signed up. True when at least one push service took it. Never throws: a lost
     * notification must not stop the next one. A phone the push service no longer knows is forgotten.
     */
    public boolean send(String title, String body, String url, String tag) {
        Store s;
        synchronized (this) {
            s = read();
        }
        if (s == null || s.phones().isEmpty()) {
            return false;
        }
        byte[] payload = payload(title, body, url, tag);
        boolean any = false;
        for (Phone p : s.phones()) {
            any |= sendTo(p, payload);
        }
        return any;
    }

    /** Sends to one phone, as it signs up: proves the whole path works there and then. */
    public boolean sendTo(Phone p, String title, String body, String url, String tag) {
        return sendTo(p, payload(title, body, url, tag));
    }

    /** What the page's service worker reads to draw the notification. */
    private byte[] payload(String title, String body, String url, String tag) {
        return json.writeValueAsBytes(Map.of("title", title, "body", body, "url", url, "tag", tag));
    }

    private boolean sendTo(Phone p, byte[] payload) {
        try {
            URI endpoint = URI.create(p.endpoint());
            HttpRequest req = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", vapid(endpoint))
                    .header("Content-Encoding", "aes128gcm")
                    .header("Content-Type", "application/octet-stream")
                    // An hour: stuffy air an hour ago says little about the air now.
                    .header("TTL", "3600")
                    .header("Urgency", "normal")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(encrypt(payload, UNB64.decode(p.p256dh()), UNB64.decode(p.auth()))))
                    .build();
            int status = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status == 404 || status == 410) {
                log.info("push service no longer knows a phone ({}); forgetting it", status);
                forget(p);
                return false;
            }
            if (status / 100 != 2) {
                log.warn("push service answered {} for {}", status, endpoint.getHost());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("push send failed: {}", e.toString());
            return false;
        }
    }

    private synchronized void forget(Phone p) {
        Store s = read();
        if (s != null) {
            List<Phone> phones = new ArrayList<>(s.phones());
            phones.removeIf(o -> o.endpoint().equals(p.endpoint()));
            write(new Store(s.privateKey(), s.publicKey(), phones));
        }
    }

    /** The Authorization header: a short-lived token for this push service, signed with this service's key. */
    String vapid(URI endpoint) throws GeneralSecurityException {
        String audience = endpoint.getScheme() + "://" + endpoint.getHost();
        long exp = Instant.now().plus(Duration.ofHours(12)).getEpochSecond();
        String header = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String claims = B64.encodeToString(("{\"aud\":\"" + audience + "\",\"exp\":" + exp + ",\"sub\":\"" + SiteAddress.url() + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        Store s;
        synchronized (this) {
            s = key();
        }
        PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(UNB64.decode(s.privateKey())));
        // P1363 is the plain 64-byte r||s a JWT wants, not the DER the JDK gives by default.
        Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
        sig.initSign(key);
        sig.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
        return "vapid t=" + header + "." + claims + "." + B64.encodeToString(sig.sign()) + ", k=" + s.publicKey();
    }

    /** What the file holds, with a key made and kept on first use. Called with the lock held. */
    private Store key() {
        Store s = read();
        if (s != null && s.privateKey() != null && s.publicKey() != null) {
            return s;
        }
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = g.generateKeyPair();
            Store made = new Store(B64.encodeToString(pair.getPrivate().getEncoded()),
                    B64.encodeToString(raw((ECPublicKey) pair.getPublic())), List.of());
            write(made);
            return made;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Null when nothing is kept yet. Called with the lock held. */
    private Store read() {
        if (file == null) {
            return memory;
        }
        if (!Files.exists(file)) {
            return null;
        }
        try {
            Store s = json.readValue(file.toFile(), Store.class);
            return new Store(s.privateKey(), s.publicKey(), s.phones() == null ? List.of() : s.phones());
        } catch (JacksonException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
            return null;
        }
    }

    /** Called with the lock held. */
    private void write(Store s) {
        if (file == null) {
            memory = s;
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            json.writeValue(tmp.toFile(), s);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the push key and phones in {}: {}", file, e.getMessage());
        }
    }

    /**
     * RFC 8291: one aes128gcm record readable only by the phone holding the private half of {@code uaPublic}
     * and the {@code authSecret}. A fresh key pair and salt for every message.
     */
    byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret) throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair as = g.generateKeyPair();
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return encrypt(plaintext, uaPublic, authSecret, as, salt);
    }

    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret, KeyPair as, byte[] salt) throws GeneralSecurityException {
        byte[] asPublic = raw((ECPublicKey) as.getPublic());
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(as.getPrivate());
        ka.doPhase(publicKey(uaPublic), true);
        byte[] ecdh = ka.generateSecret();

        byte[] keyInfo = concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublic, asPublic);
        byte[] ikm = hkdf(authSecret, ecdh, keyInfo, 32);
        byte[] cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);

        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        // 0x02 marks the last (and only) record.
        byte[] sealed = c.doFinal(concat(plaintext, new byte[] {2}));

        return ByteBuffer.allocate(16 + 4 + 1 + asPublic.length + sealed.length)
                .put(salt).putInt(4096).put((byte) asPublic.length).put(asPublic).put(sealed).array();
    }

    /** HKDF-SHA256 for outputs of one block, which is all this needs. */
    static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        return java.util.Arrays.copyOf(mac.doFinal(), length);
    }

    /** A P-256 public key as the 65 bytes the web uses: 0x04, then x and y. */
    static byte[] raw(ECPublicKey key) {
        ECPoint w = key.getW();
        return concat(new byte[] {4}, fixed(w.getAffineX()), fixed(w.getAffineY()));
    }

    static ECPublicKey publicKey(byte[] raw) throws GeneralSecurityException {
        if (raw.length != 65 || raw[0] != 4) {
            throw new GeneralSecurityException("not an uncompressed P-256 key");
        }
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = p.getParameterSpec(ECParameterSpec.class);
        ECPoint point = new ECPoint(new BigInteger(1, java.util.Arrays.copyOfRange(raw, 1, 33)),
                new BigInteger(1, java.util.Arrays.copyOfRange(raw, 33, 65)));
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
    }

    private static byte[] fixed(BigInteger n) {
        byte[] b = n.toByteArray();
        byte[] out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        ByteBuffer b = ByteBuffer.allocate(n);
        for (byte[] p : parts) {
            b.put(p);
        }
        return b.array();
    }
}
