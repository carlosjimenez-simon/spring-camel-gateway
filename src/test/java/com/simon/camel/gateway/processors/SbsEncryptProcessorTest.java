package com.simon.camel.gateway.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class SbsEncryptProcessorTest {

    private static final String JSON = "{\"sponsor\":\"Ñandú\",\"nombre\":\"José Pérez\",\"direccion\":\"Cra 7 # 45-10\"}";

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        return gen.generateKeyPair();
    }

    private static String toPem(PublicKey key) {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(key.getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + b64 + "\n-----END PUBLIC KEY-----\n";
    }

    @SuppressWarnings("unchecked")
    private static String decrypt(String body, KeyPair pair) throws Exception {
        Map<String, String> m = new ObjectMapper().readValue(body, Map.class);
        Base64.Decoder d = Base64.getDecoder();

        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.DECRYPT_MODE, pair.getPrivate());
        byte[] aesKey = rsa.doFinal(d.decode(m.get("key")));
        assertEquals(32, aesKey.length);

        Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new IvParameterSpec(d.decode(m.get("iv"))));
        return new String(aes.doFinal(d.decode(m.get("data"))), StandardCharsets.UTF_8);
    }

    @Test
    void encryptRoundTripAndSizes() throws Exception {
        KeyPair pair = newKeyPair();
        String body = SbsEncryptProcessor.encrypt(JSON, pair.getPublic());

        @SuppressWarnings("unchecked")
        Map<String, String> m = new ObjectMapper().readValue(body, Map.class);
        assertEquals(344, m.get("key").length());
        assertEquals(24, m.get("iv").length());
        assertTrue(m.get("key").endsWith("=="));
        assertTrue(m.get("iv").endsWith("=="));

        assertEquals(JSON, decrypt(body, pair));
    }

    @Test
    void eachRequestUsesNewKeyAndIv() throws Exception {
        KeyPair pair = newKeyPair();
        String a = SbsEncryptProcessor.encrypt(JSON, pair.getPublic());
        String b = SbsEncryptProcessor.encrypt(JSON, pair.getPublic());
        assertNotEquals(a, b);
    }

    @Test
    void parsePemWithRealAndEscapedNewlines() throws Exception {
        KeyPair pair = newKeyPair();
        String pem = toPem(pair.getPublic());
        assertEquals(pair.getPublic(), SbsEncryptProcessor.parsePublicKey(pem));
        // Como queda a veces al guardarlo en un JSON de Secrets Manager
        assertEquals(pair.getPublic(), SbsEncryptProcessor.parsePublicKey(pem.replace("\n", "\\n")));
    }

    @Test
    void processorEncryptsOnlyWhenEnabled() throws Exception {
        KeyPair pair = newKeyPair();
        SbsEncryptProcessor processor = new SbsEncryptProcessor();

        // Desactivado: el body no cambia
        Exchange off = new DefaultExchange(new DefaultCamelContext());
        off.getIn().setBody(JSON.getBytes(StandardCharsets.UTF_8));
        processor.process(off);
        assertEquals(JSON, off.getIn().getBody(String.class));

        // Activado: body cifrado que SBS (clave privada) puede descifrar
        Exchange on = new DefaultExchange(new DefaultCamelContext());
        on.getIn().setHeader("MetodoDestino", "POST");
        on.getIn().setBody(JSON.getBytes(StandardCharsets.UTF_8));
        on.setProperty(SbsEncryptProcessor.PROP_ENABLED, true);
        on.setProperty(SbsEncryptProcessor.PROP_PUBLIC_KEY, toPem(pair.getPublic()));
        processor.process(on);
        assertEquals(JSON, decrypt(on.getIn().getBody(String.class), pair));
    }
}
