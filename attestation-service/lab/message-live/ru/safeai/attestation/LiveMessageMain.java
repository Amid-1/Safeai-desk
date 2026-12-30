package ru.safeai.attestation;

import ru.safeai.gateway.erasure.LiveMessageFlow;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Interactive local acceptance entry point. The parent owns the administrative
 * clients. Only the two one-use signing tokens reach this process over stdin.
 */
final class LiveMessageMain {
    private LiveMessageMain() { }

    private static String read(BufferedReader input, String format) throws Exception {
        String line = input.readLine();
        if (line == null || !line.matches(format)) throw new IllegalStateException("Lab input denied");
        return line;
    }

    private static void send(String value) {
        System.out.println(value);
        System.out.flush();
        if (System.out.checkError()) throw new IllegalStateException("Lab monitor disconnected");
    }

    public static void main(String[] args) {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            if (args.length != 0 || !"false".equals(System.getProperty("sun.net.http.retryPost"))) {
                throw new IllegalArgumentException("Expected private launcher");
            }
            send("R3B-LIVE-READY");
            UUID owner = UUID.fromString(read(input, "[0-9a-f-]{36}"));
            UUID approver = UUID.fromString(read(input, "[0-9a-f-]{36}"));
            String mfa = read(input, "[0-9a-f]{88}");
            String first = read(input, "[A-Za-z0-9._-]{8,1024}");
            String permit = read(input, "[0-9a-f]{88}");
            var transit = new LiveMessageTransit(18200, mfa, first, permit, read(input, "[A-Za-z0-9._-]{8,1024}"));
            LiveMessageFlow.run(owner, approver, permit, transit, LiveMessageIdentity::authenticate,
                    (deployment, start, end) -> {
                // A fresh challenge per read. No cached success if the monitor is unavailable.
                String challenge = LabBrowserOidc.random();
                send("R3B-CHECK " + challenge);
                String response = read(input, "[a-zA-Z0-9_-]{43} [0-9a-f]{64} [0-9a-f]{64}");
                String[] fields = response.split(" ");
                if (!challenge.equals(fields[0])) throw new IllegalStateException("Monitor desynchronized");
                return new Policy(deployment, StepUpOidc.ISSUER, StepUpOidc.CLIENT, 1, fields[1], fields[2],
                        mfa, start, end);
            });
            send("R3B-LIVE-RECONCILED");
        } catch (Exception | AssertionError | LinkageError denied) {
            System.err.println("R3B-LIVE-DENIED");
            System.exit(1);
        }
    }
}
