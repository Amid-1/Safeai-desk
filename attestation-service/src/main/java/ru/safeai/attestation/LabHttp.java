package ru.safeai.attestation;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Explicit loopback only; no redirects, proxy, cookies, secret logging or caller-selected endpoint. */
final class LabHttp {
    private LabHttp() { }

    static byte[] exchange(String path, String body, String contentType, String token) throws Exception {
        URI uri = reviewedEndpoint(path, body, contentType, token);
        // URLConnection may consult global handlers. Never use ambient cookies or credentials.
        if (java.net.CookieHandler.getDefault() != null || java.net.Authenticator.getDefault() != null) {
            throw new IllegalStateException("Ambient HTTP credentials forbidden");
        }
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            if (token != null) conn.setRequestProperty("X-Vault-Token", token);
            if (body != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (var stream = conn.getOutputStream()) { stream.write(bytes); }
            }
            if (conn.getResponseCode() != 200) throw new IllegalStateException("Lab HTTP denied");
            try (var stream = conn.getInputStream()) {
                byte[] bytes = stream.readNBytes(131073);
                if (bytes.length > 131072) throw new IllegalStateException("Lab response too large");
                return bytes;
            }
        } finally { conn.disconnect(); }
    }

    static URI reviewedEndpoint(String path, String body, String contentType, String token) {
        String oidc = "http://127.0.0.1:18881/realms/safeai-erasure-lab/protocol/openid-connect";
        String transit = "http://127.0.0.1:18200/v1/transit/sign/";
        boolean valid;
        if ((oidc + "/certs").equals(path)) {
            valid = body == null && contentType == null && token == null;
        } else if ((oidc + "/token").equals(path)) {
            valid = body != null && "application/x-www-form-urlencoded".equals(contentType) && token == null;
        } else if ((transit + "lab-identity").equals(path) || (transit + "lab-permit").equals(path)) {
            valid = body != null && "application/json".equals(contentType) && token != null
                && token.matches("[A-Za-z0-9._-]{8,1024}");
        } else {
            valid = false;
        }
        if (!valid || (body != null && (body.length() > 131072
            || body.getBytes(StandardCharsets.UTF_8).length > 131072))) {
            throw new IllegalArgumentException("Only fixed diagnostic HTTP requests allowed");
        }
        return URI.create(path);
    }

    static String form(Map<String,String> fields) {
        return fields.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(java.util.stream.Collectors.joining("&"));
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
