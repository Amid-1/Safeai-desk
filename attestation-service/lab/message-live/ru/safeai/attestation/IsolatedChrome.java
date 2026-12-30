package ru.safeai.attestation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

/** A disposable Chrome profile for exactly one actor. Never touch the operator's usual browser profile. */
final class IsolatedChrome implements AutoCloseable {
    private final Path directory;
    private Process child;
    private final Thread shutdown = new Thread(() -> {
        try {
            cleanup();
        } catch (Exception ignored) {
            // Best effort only during JVM shutdown.
        }
    });

    IsolatedChrome() throws IOException {
        directory = Files.createTempDirectory("safeai-r3b-browser-");
        Runtime.getRuntime().addShutdownHook(shutdown);
    }

    synchronized void open(String url) {
        if (child != null || !url.matches("http://localhost:18882/[A-Za-z0-9_-]{43}")) {
            throw new IllegalStateException("Unexpected lab browser request");
        }
        String chrome = System.getProperty("os.name").startsWith("Mac")
                ? "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" : "/usr/bin/google-chrome";
        try {
            child = new ProcessBuilder(chrome, "--user-data-dir=" + directory, "--incognito", "--no-first-run",
                    "--no-default-browser-check", "--disable-sync", "--disable-background-mode", url)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException failure) {
            throw new IllegalStateException("Local Chrome required");
        }
    }

    private synchronized void cleanup() throws IOException, InterruptedException {
        if (child != null && child.isAlive()) {
            child.destroy();
            if (!child.waitFor(3, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IOException("Browser did not exit");
            }
        }
        if (Files.exists(directory)) {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Override public void close() throws IOException {
        try {
            cleanup();
            Runtime.getRuntime().removeShutdownHook(shutdown);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Browser close interrupted");
        }
    }
}
