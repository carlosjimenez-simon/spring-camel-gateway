package com.simon.camel.gateway.strategy.rest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.camel.Exchange;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.simon.camel.gateway.processors.SbsEncryptProcessor;
import com.simon.camel.gateway.services.AmazonSecretsService;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class SBSAuthStrategy implements IRestSecurityStrategy {

    @Autowired
    private AmazonSecretsService secretsService;

    // Valor por defecto del flag de cifrado cuando el request no trae
    // 'encrypt-payload'
    @Value("${simon.sbs.encrypt-payload:false}")
    private boolean encryptPayloadDefault;

    private final org.springframework.web.client.RestTemplate restTemplate = new org.springframework.web.client.RestTemplate();

    @Override
    public String getFunctionName() {
        return "sbs-auth";
    }

    @SuppressWarnings("unchecked")
    @Override
    public void apply(Exchange exchange, Map<String, Object> headerConfig, Map<String, Object> datos) throws Exception {

        // 1. Obtener nombre del secreto
        List<Map<String, String>> params = (List<Map<String, String>>) headerConfig.get("function-parameters");
        String secretName = "default/sbs-secret";
        if (params != null) {
            secretName = params.stream()
                    .filter(p -> "secret-name".equals(p.get("name")))
                    .map(p -> p.get("value"))
                    .findFirst()
                    .orElse("default/sbs-secret");
        }

        log.info("Buscando secreto en AWS Secrets Manager para SBS {}", secretName);

        // 2. Extraer credenciales y metadatos de AWS
        Map<String, String> secrets = secretsService.getAwsSecret(secretName);
        String appKey = secrets.get("appKey");
        String user = secrets.get("user");

        if (appKey == null || user == null) {
            throw new IllegalStateException("El secreto de AWS no contiene las llaves 'appKey' o 'user' para SBS");
        }

        // 3. Obtener el Token de SBS (opcional: 'auth-url' en el secreto, por ambiente)
        String authUrl = secrets.get("auth-url");
        if (authUrl == null || authUrl.isBlank()) {
            authUrl = "https://devsyli.sbseguros.co/sbs-api-fileProcessing/api/auth";
        }

        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        Map<String, String> authBody = new HashMap<>();
        authBody.put("appKey", appKey);
        authBody.put("user", user);

        org.springframework.http.HttpEntity<Map<String, String>> request = new org.springframework.http.HttpEntity<>(
                authBody, headers);

        log.info("Llamando al servicio de autenticacion de SBS...");
        org.springframework.http.ResponseEntity<Map> response = restTemplate.postForEntity(authUrl, request, Map.class);

        Map<String, Object> responseBody = response.getBody();
        if (responseBody == null || !responseBody.containsKey("data")) {
            throw new IllegalStateException("Respuesta de auth SBS invalida o sin data");
        }

        Map<String, Object> data = (Map<String, Object>) responseBody.get("data");
        String token = (String) data.get("token");

        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("El token recuperado de SBS esta vacio");
        }

        log.info("Token de SBS recuperado exitosamente.");

        // 4. Inyectar las cabeceras en el mensaje de Camel para los endpoints
        // subsecuentes
        exchange.getIn().setHeader("Authorization", "Bearer " + token);
        exchange.getIn().setHeader("Content-Type", "application/json");
        exchange.getIn().setHeader("Accept", "*/*");

        // 5. Cifrado opcional del payload (guia SBS: AES-256-CBC + RSA-2048).
        // El cifrado en si lo ejecuta SbsEncryptProcessor en la ruta, despues del
        // marshal.
        configureEncryption(exchange, params, secrets);
    }

    /*
     * *
     * Flag por request en header.function-parameters:
     * { "name": "encrypt-payload", "value": "true" }
     * Si no viene, se usa simon.sbs.encrypt-payload (defecto false).
     *
     * Llave publica: se toma del secreto (por defecto la llave 'public-key'); se
     * puede
     * elegir otra llave del secreto con el parametro 'public-key-name'.
     */
    private void configureEncryption(Exchange exchange, List<Map<String, String>> params,
            Map<String, String> secrets) {

        String flag = getParam(params, "encrypt-payload");
        boolean encrypt = flag != null ? Boolean.parseBoolean(flag.trim()) : encryptPayloadDefault;

        exchange.setProperty(SbsEncryptProcessor.PROP_ENABLED, encrypt);
        if (!encrypt) {
            log.info("Cifrado de payload SBS desactivado para este request.");
            return;
        }

        String keyName = getParam(params, "public-key-name");
        if (keyName == null || keyName.isBlank()) {
            keyName = "public-key";
        }

        String publicKeyPem = secrets.get(keyName);
        if (publicKeyPem == null || publicKeyPem.isBlank()) {
            throw new IllegalStateException(
                    "Cifrado SBS activo pero el secreto de AWS no contiene la llave publica '" + keyName + "'");
        }

        exchange.setProperty(SbsEncryptProcessor.PROP_PUBLIC_KEY, publicKeyPem);
        log.info("Cifrado de payload SBS ACTIVADO (llave publica del secreto: '{}').", keyName);
    }

    private String getParam(List<Map<String, String>> params, String name) {
        if (params == null) {
            return null;
        }
        return params.stream()
                .filter(p -> name.equals(p.get("name")))
                .map(p -> p.get("value"))
                .findFirst()
                .orElse(null);
    }
}