package ru.clearbarn.logbuilder.acceptance;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Runs the repackaged application in its own JVM, isolated from local .env files and databases. */
final class AcceptanceServer implements AutoCloseable {
    private static final String PASSWORD = "acceptance-only";
    private static final Path BIN = Path.of(System.getProperty("java.home"), "bin");
    private final Process process;
    final URI base;

    static SSLContext createTls(Path store) throws Exception {
        var keytool = new ProcessBuilder(BIN.resolve("keytool").toString(), "-genkeypair", "-alias", "local",
            "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1",
            "-validity", "1", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD)
            .redirectErrorStream(true).start();
        if (!keytool.waitFor(30, TimeUnit.SECONDS)) {
            keytool.destroyForcibly();
            throw new IOException("Timed out creating local TLS certificate");
        }
        if (keytool.exitValue() != 0) throw new IOException(new String(keytool.getInputStream().readAllBytes()));
        var keys = KeyStore.getInstance(store.toFile(), PASSWORD.toCharArray());
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, PASSWORD.toCharArray());
        var trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("local", keys.getCertificate("local"));
        try (var output = Files.newOutputStream(store.resolveSibling("trust.p12"))) {
            trusted.store(output, PASSWORD.toCharArray());
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        var tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }

    AcceptanceServer(Path store, SSLContext tls, EmbeddedPostgres db, TestIdentityProvider provider) throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            base = URI.create("https://127.0.0.1:" + socket.getLocalPort());
        }
        var log = Files.createTempFile(store.getParent(), "app-", ".log");
        var builder = new ProcessBuilder(BIN.resolve("java").toString(),
            "-Djavax.net.ssl.trustStore=" + store.resolveSibling("trust.p12"),
            "-Djavax.net.ssl.trustStorePassword=" + PASSWORD,
            "-jar", System.getProperty("acceptance.jar"),
            "--server.address=127.0.0.1", "--server.port=" + base.getPort(),
            "--server.ssl.enabled=true", "--server.ssl.key-store=" + store.toUri(),
            "--server.ssl.key-store-password=" + PASSWORD, "--server.ssl.key-store-type=PKCS12",
            "--spring.datasource.url=" + db.getJdbcUrl("postgres", "postgres"),
            "--spring.datasource.username=postgres", "--spring.datasource.password=",
            "--clearbarn.directory.enabled=false", "--clearbarn.directory.local-preview.enabled=false",
            "--clearbarn.oidc.enabled=true", "--clearbarn.oidc.issuer=" + provider.issuer,
            "--clearbarn.oidc.client-id=" + TestIdentityProvider.CLIENT,
            "--clearbarn.oidc.client-secret=" + TestIdentityProvider.SECRET,
            "--clearbarn.oidc.redirect-uri=" + base.resolve(TestIdentityProvider.CALLBACK));
        builder.environment().keySet().removeIf(key -> key.startsWith("SPRING_") || key.startsWith("CLEARBARN_")
            || key.startsWith("DB_") || key.startsWith("SERVER_"));
        process = builder.directory(store.getParent().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            awaitHealth(tls, log);
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    private void awaitHealth(SSLContext tls, Path log) throws Exception {
        var health = HttpRequest.newBuilder(base.resolve("/actuator/health")).timeout(Duration.ofSeconds(3)).build();
        long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
        IOException last = null;
        try (var client = HttpClient.newBuilder().sslContext(tls).build()) {
            while (process.isAlive() && System.nanoTime() < deadline) {
                try {
                    if (client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) return;
                } catch (IOException starting) {
                    last = starting;
                }
                process.waitFor(250, TimeUnit.MILLISECONDS);
            }
        }
        throw new IOException("Application did not become ready.\n" + Files.readString(log), last);
    }

    @Override public void close() throws InterruptedException {
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
    }
}
