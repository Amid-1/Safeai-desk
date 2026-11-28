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
        URI uri = URI.create(path);
        if (!"http".equals(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getRawQuery() != null
            || uri.getFragment() != null || !"127.0.0.1".equals(uri.getHost())
            || (uri.getPort() != 18881 && uri.getPort() != 18200)) {
            throw new IllegalArgumentException("Only fixed loopback services allowed");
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

    static String form(Map<String,String> fields) {
        return fields.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(java.util.stream.Collectors.joining("&"));
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
