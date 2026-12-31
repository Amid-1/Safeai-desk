// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountRealm.java
package ru.safeai.gateway.erasure;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

// Только отдельный тестовый realm. Требуется полный список клиентов, видимых оператору.
final class AccountRealm {
    private final HttpClient http;
    private final String root;
    private final String authorization;
    private final Set<UUID> expected;
    private final JsonMapper json = JsonMapper.builder().build();

    AccountRealm(HttpClient http,String issuer,String token,String clients) {
        if (!issuer.matches("https://[a-zA-Z0-9.-]+(:[0-9]+)?/realms/[a-zA-Z0-9_-]+")
                || issuer.endsWith("/master") || token.isBlank()) throw new SecurityException("R6_REALM");
        this.http=http;
        root=issuer.replace("/realms/","/admin/realms/");
        authorization="Bearer "+token;
        var ids = Arrays.stream(clients.split(",",-1)).map(UUID::fromString).toList();
        expected=Set.copyOf(ids);
        if (expected.isEmpty() || expected.size()!=ids.size() || expected.size()>100)
            throw new SecurityException("R6_CLIENTS");
    }

    private JsonNode call(String method,String path) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(root+path)).timeout(Duration.ofSeconds(6))
                .header("Authorization",authorization).header("Content-Type","application/json")
                .method(method,method.equals("PUT") ? HttpRequest.BodyPublishers.ofString("{\"enabled\":false}")
                        : HttpRequest.BodyPublishers.noBody()).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofString());
        String body=result.body();
        if (result.statusCode()!=("GET".equals(method)?200:204) || body==null || body.length()>1048576)
            throw new SecurityException("R6_IDENTITY_RESPONSE");
        return "GET".equals(method) ? json.readTree(body) : json.createObjectNode();
    }

    private void clients() throws Exception {
        var all=call("GET","/clients?first=0&max=101&briefRepresentation=true");
        if (!all.isArray() || all.size()!=expected.size()) throw new SecurityException("R6_CLIENTS");
        Set<UUID> ids=new HashSet<>();
        for (int i=0;i<all.size();i++) ids.add(UUID.fromString(all.get(i).path("id").asString()));
        if (!ids.equals(expected)) throw new SecurityException("R6_CLIENTS");
    }

    private void checkUser(UUID sub,boolean disabled) throws Exception {
        var user=call("GET","/users/"+sub);
        if (!sub.toString().equals(user.path("id").asString()) || !user.path("enabled").isBoolean()
                || (disabled && user.path("enabled").asBoolean())) throw new SecurityException("R6_IDENTITY");
    }

    private void sessions(UUID sub,boolean revoke) throws Exception {
        String user="/users/"+sub;
        var live=call("GET",user+"/sessions");
        if (!live.isArray() || live.size()!=0) throw new SecurityException("R6_SESSIONS");
        Set<UUID> seen=new HashSet<>();
        for (var client:expected) {
            var offline=call("GET",user+"/offline-sessions/"+client);
            if (!offline.isArray() || (!revoke && offline.size()!=0)) throw new SecurityException("R6_OFFLINE");
            for (int i=0;i<offline.size();i++) {
                var session=offline.get(i);
                if (!sub.toString().equals(session.path("userId").asString())) throw new SecurityException("R6_SESSION_OWNER");
                var id=UUID.fromString(session.path("id").asString());
                if (seen.add(id)) call("DELETE","/sessions/"+id+"?isOffline=true");
            }
        }
    }

    void disable(UUID sub) throws Exception {
        clients();
        checkUser(sub,false);
        call("PUT","/users/"+sub);
        checkUser(sub,true);
        call("POST","/users/"+sub+"/logout");
        sessions(sub,true);
        verify(sub);
    }

    void verify(UUID sub) throws Exception {
        clients();
        checkUser(sub,true);
        sessions(sub,false);
    }
}
