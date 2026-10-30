package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** The phone's side of RFC 8291, written out separately here, must read what WebPush sealed. */
class WebPushTest {

    @Test
    void thePhoneCanReadWhatWasSent() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair phone = g.generateKeyPair();
        byte[] phonePublic = WebPush.raw((ECPublicKey) phone.getPublic());
        byte[] auth = new byte[16];
        new java.security.SecureRandom().nextBytes(auth);
        byte[] message = "{\"title\":\"CO2 above 800 ppm\",\"body\":\"Open a window.\"}".getBytes(StandardCharsets.UTF_8);

        byte[] sealed = new WebPush("").encrypt(message, phonePublic, auth);

        assertThat(open(sealed, phone, phonePublic, auth)).isEqualTo(message);
    }

    /** The worked example in RFC 8291 (section 5 and appendix A), byte for byte. */
    @Test
    void matchesTheStandardsOwnExample() throws Exception {
        java.util.Base64.Decoder d = java.util.Base64.getUrlDecoder();
        byte[] asPublic = d.decode("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8");
        java.security.AlgorithmParameters p = java.security.AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        java.security.PrivateKey asPrivate = java.security.KeyFactory.getInstance("EC").generatePrivate(new java.security.spec.ECPrivateKeySpec(
                new java.math.BigInteger(1, d.decode("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")),
                p.getParameterSpec(java.security.spec.ECParameterSpec.class)));
        KeyPair as = new KeyPair(WebPush.publicKey(asPublic), asPrivate);

        byte[] sealed = WebPush.encrypt("When I grow up, I want to be a watermelon".getBytes(StandardCharsets.US_ASCII),
                d.decode("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
                d.decode("BTBZMqHH6r4Tts7J_aSIgg"), as, d.decode("DGv6ra1nlYgDCS1FRnbzlw"));

        // The 86-byte header, then the ciphertext, as the RFC prints them.
        assertThat(sealed).isEqualTo(cat(
                d.decode("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"),
                d.decode("8pfeW0KbunFT06SuDKoJH9Ql87S1QUrdirN6GcG7sFz1y1sqLgVi1VhjVkHsUoEsbI_0LpXMuGvnzQ")));
    }

    @Test
    void onlyPushServicesAreStored() {
        assertThat(WebPush.isPushService("https://web.push.apple.com/QGuQyavXut")).isTrue();
        assertThat(WebPush.isPushService("https://fcm.googleapis.com/fcm/send/abc")).isTrue();
        assertThat(WebPush.isPushService("http://web.push.apple.com/abc")).isFalse();
        assertThat(WebPush.isPushService("https://127.0.0.1:8280/api")).isFalse();
        assertThat(WebPush.isPushService("https://evil.example/web.push.apple.com")).isFalse();
        assertThat(WebPush.isPushService("not a url")).isFalse();
    }

    @Test
    void theSignatureIsAPlainJwtSignature() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair k = g.generateKeyPair();
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initSign(k.getPrivate());
        s.update(new byte[] {1});
        assertThat(s.sign()).hasSize(64);
        assertThat(WebPush.publicKey(WebPush.raw((ECPublicKey) k.getPublic()))).isEqualTo(k.getPublic());
    }

    /** RFC 8291 section 3 from the receiving end. */
    private static byte[] open(byte[] body, KeyPair phone, byte[] phonePublic, byte[] auth) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(body);
        byte[] salt = new byte[16];
        b.get(salt);
        assertThat(b.getInt()).isEqualTo(4096);
        byte[] serverPublic = new byte[b.get()];
        b.get(serverPublic);
        byte[] sealed = new byte[b.remaining()];
        b.get(sealed);

        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(phone.getPrivate());
        ka.doPhase(WebPush.publicKey(serverPublic), true);
        byte[] ecdh = ka.generateSecret();

        byte[] prkKey = hmac(auth, ecdh);
        byte[] info = ByteBuffer.allocate(14 + 65 + 65).put("WebPush: info\0".getBytes(StandardCharsets.US_ASCII))
                .put(phonePublic).put(serverPublic).array();
        byte[] ikm = hmac(prkKey, cat(info, new byte[] {1}));
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, cat("Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), new byte[] {1})), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, cat("Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), new byte[] {1})), 12);

        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] padded = c.doFinal(sealed);
        assertThat(padded[padded.length - 1]).isEqualTo((byte) 2);
        return Arrays.copyOf(padded, padded.length - 1);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static byte[] cat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

}
