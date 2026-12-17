package com.simon.camel.gateway.processors;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;

import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Capa de cifrado hibrido (AES-256-CBC + RSA-2048 PKCS#1 v1.5) para las
 * peticiones a SBS Seguros (guia "Cifrado de la peticion de emision individual
 * por API").
 *
 * El JSON de emision NO cambia: este processor solo envuelve el body ya
 * serializado en {"key","iv","data"}.
 *
 * Se activa unicamente si el exchange tiene la propiedad
 * {@link #PROP_ENABLED}=true (la fija SBSAuthStrategy segun el flag del
 * request) y la llave publica PEM en {@link #PROP_PUBLIC_KEY}.
 *
 * Se debe invocar DESPUES de serializar el body a JSON (marshal) y ANTES de
 * enviarlo al backend.
 */
@Slf4j
@Component("sbsEncryptProcessor")
public class SbsEncryptProcessor implements Processor {

    /** Exchange property (Boolean): indica si se debe cifrar el body. */
    public static final String PROP_ENABLED = "SbsEncryptEnabled";

    /** Exchange property (String): llave publica RSA de SBS en formato PEM. */
    public static final String PROP_PUBLIC_KEY = "SbsPublicKeyPem";

    // Paso 2 y 3 de la guia: AES e IV nuevos en CADA peticion (nunca estaticos)
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Paso 0 de la guia: la llave publica se carga una sola vez y se reutiliza
    private final Map<String, PublicKey> publicKeyCache = new ConcurrentHashMap<>();

    @Override
    public void process(Exchange exchange) throws Exception {
        if (!Boolean.TRUE.equals(exchange.getProperty(PROP_ENABLED, Boolean.class))) {
            return;
        }

        String method = exchange.getIn().getHeader("MetodoDestino", String.class);
        if ("GET".equalsIgnoreCase(method)) {
            log.info("[SbsEncryptProcessor] Metodo GET sin body: no se cifra.");
            return;
        }

        byte[] bodyBytes = exchange.getIn().getBody(byte[].class);
        if (bodyBytes == null || bodyBytes.length == 0) {
            log.info("[SbsEncryptProcessor] Body vacio: no se cifra.");
            return;
        }

        String pem = exchange.getProperty(PROP_PUBLIC_KEY, String.class);
        if (pem == null || pem.isBlank()) {
            throw new IllegalStateException(
                    "El cifrado SBS esta activo pero no se encontro la llave publica (property " + PROP_PUBLIC_KEY
                            + ")");
        }

        PublicKey publicKey = publicKeyCache.computeIfAbsent(normalizePem(pem), b64 -> parsePublicKey(pem));

        // El body ya viene serializado a JSON (UTF-8) por el marshal de la ruta
        String jsonRequest = new String(bodyBytes, StandardCharsets.UTF_8);
        String encryptedBody = encrypt(jsonRequest, publicKey);

        // IMPORTANTE: no se loguea el JSON en claro ni la llave AES (guia sec. 6)
        log.info("[SbsEncryptProcessor] Request SBS cifrado. Tamano original: {} bytes, cifrado: {} bytes",
                bodyBytes.length, encryptedBody.length());

        exchange.getIn().setBody(encryptedBody);
        exchange.getIn().setHeader(Exchange.CONTENT_TYPE, "application/json");
    }

    /**
     * Recibe el JSON de emision en claro y devuelve el cuerpo cifrado
     * {key, iv, data} (pasos 1 a 6 de la guia).
     */
    public static String encrypt(String jsonRequest, PublicKey sbsPublicKey) throws Exception {
        // Pasos 2 y 3: llave AES-256 e IV de 16 bytes nuevos en cada llamada
        KeyGenerator keyGen = KeyGenerator.getInstance("AES");
        keyGen.init(256, RANDOM);
        SecretKey aesKey = keyGen.generateKey();

        byte[] iv = new byte[16];
        RANDOM.nextBytes(iv);

        // Paso 4: cifrar el JSON (UTF-8) con AES-256-CBC
        Cipher aesCipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aesCipher.init(Cipher.ENCRYPT_MODE, aesKey, new IvParameterSpec(iv));
        byte[] encryptedData = aesCipher.doFinal(jsonRequest.getBytes(StandardCharsets.UTF_8));

        // Paso 5: cifrar los 32 bytes de la llave AES con RSA PKCS#1 v1.5 (no OAEP)
        Cipher rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsaCipher.init(Cipher.ENCRYPT_MODE, sbsPublicKey);
        byte[] encryptedKey = rsaCipher.doFinal(aesKey.getEncoded());

        // Paso 6: Base64 estandar y armado del cuerpo
        Base64.Encoder b64 = Base64.getEncoder();
        String keyB64 = b64.encodeToString(encryptedKey);
        if (keyB64.length() != 344) {
            throw new IllegalStateException("El campo 'key' cifrado mide " + keyB64.length()
                    + " caracteres (esperado 344). La llave publica de SBS no es RSA-2048 o no se cargo bien.");
        }

        Map<String, String> body = new LinkedHashMap<>();
        body.put("key", keyB64);
        body.put("iv", b64.encodeToString(iv));
        body.put("data", b64.encodeToString(encryptedData));
        return MAPPER.writeValueAsString(body);
    }

    /**
     * Paso 0: construye la llave publica a partir del PEM (X.509
     * SubjectPublicKeyInfo). Acepta tambien un certificado X.509 PEM.
     */
    public static PublicKey parsePublicKey(String pem) {
        try {
            byte[] der = Base64.getDecoder().decode(normalizePem(pem));
            if (pem.contains("BEGIN CERTIFICATE")) {
                return CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(der)).getPublicKey();
            }
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo cargar la llave publica PEM de SBS: " + e.getMessage(), e);
        }
    }

    /**
     * Quita las lineas BEGIN/END y cualquier salto de linea o espacio (incluyendo
     * "\n" escapados literalmente, tipicos cuando el PEM se guarda en un JSON de
     * Secrets Manager).
     */
    static String normalizePem(String pem) {
        return pem.replaceAll("-----[A-Z ]+-----", "")
                .replace("\\r", "")
                .replace("\\n", "")
                .replaceAll("\\s", "");
    }
}
