package com.specdriven.regression.provider.nats;

import static org.assertj.core.api.Assertions.assertThat;
import com.specdriven.regression.provider.runtime.*;
import com.specdriven.regression.provider.LoopbackTestListener;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A loopback protocol peer checks framing; this is not public-product execution evidence. */
class NatsNativeProtocolTest {
    @TempDir Path temporary;
    static final String SUBJECT = "sit." + "a".repeat(32) + ".echo";

    @Test void publishRequiresTheExactNativeEcho() throws Exception {
        try (Peer peer = new Peer("echo")) {
            var result = publish(peer.port(), "PT0.5S");
            assertThat(result.passed()).as(String.valueOf(result.failure())).isTrue();
            assertThat(result.outputs()).containsEntry("published", true);
            peer.completed();
        }
    }

    @ParameterizedTest @ValueSource(strings={"pong", "wrong", "wrong_subject", "wrong_sid", "oversized", "truncated", "bad_crlf", "bad_utf8", "error", "long_line"})
    void invalidOrMissingNativeEchoCannotPass(String response) throws Exception {
        try (Peer peer = new Peer(response)) {
            var result = publish(peer.port(), "PT0.2S");
            assertThat(result.passed()).as(response).isFalse();
            assertThat(result.failure()).isNotNull();
            assertThat(result.outputs()).doesNotContainEntry("published", true);
            peer.completed();
        }
    }

    @Test void partialBodyCannotOutliveTheWholeOperationDeadline() throws Exception {
        try (Peer peer = new Peer("stall")) {
            long started = System.nanoTime();
            var result = publish(peer.port(), "PT0.1S");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
            assertThat(result.passed()).isFalse();
        }
    }

    @Test void absentListenerIsAConnectionFailure() throws Exception {
        int port;
        try (ServerSocket unused = LoopbackTestListener.ipv4()) { port = unused.getLocalPort(); }
        var result = publish(port, "PT0.1S");
        assertThat(result.passed()).isFalse();
        assertThat(result.failure().code()).isEqualTo("NATS_CONNECTION_FAILED");
    }

    @Test void closesWithoutSendingCredentialsWhenTheLoopbackServerRequiresTls() throws Exception {
        try (Peer peer = new Peer("tls_required")) {
            var result = publish("nats://fixture-user:fixture-value@127.0.0.1:" + peer.port(), "PT1S");
            assertThat(result.passed()).isFalse();
            assertThat(result.failure().code()).isEqualTo("NATS_CONNECTION_FAILED");
            peer.completed();
        }
    }

    ProviderOperationResult publish(int port, String timeout) {
        return publish("nats://127.0.0.1:" + port, timeout);
    }

    ProviderOperationResult publish(String connection, String timeout) {
        System.setProperty("NATS_NATIVE_PROTOCOL_TEST", connection);
        try {
            var context = new ProviderExecutionContext("bus", "nats", "native_test", "native", temporary, temporary,
                    Map.of(), Map.of(), Map.of("connection", Map.of("secret_ref", "env://NATS_NATIVE_PROTOCOL_TEST"),
                    "subject", SUBJECT, "timeout", timeout, "poll_interval", "PT0.01S"));
            return new NatsProviderRuntime().execute(context, new ProviderOperationRequest("nats_publish",
                    List.of(Map.of("bind_as", "payload", "ref", "{\"id\":\"reviewed\"}")), Map.of("_operation_id", "publish")));
        } finally { System.clearProperty("NATS_NATIVE_PROTOCOL_TEST"); }
    }

    @ParameterizedTest @ValueSource(strings={"wrong_sid", "wrong_subject"})
    void completeMalformedIdentityResponseCannotRequireSecondWrite(String behavior) throws Exception {
        byte[] payload = "{\"id\":\"reviewed\"}".getBytes(StandardCharsets.UTF_8);
        var output = new FirstWriteThenClosed();
        org.assertj.core.api.Assertions.assertThatCode(() -> Peer.writeResponse(output, behavior, payload))
                .doesNotThrowAnyException();
        String subject = behavior.equals("wrong_subject") ? "other.subject" : SUBJECT;
        String sid = behavior.equals("wrong_sid") ? "2" : "1";
        var expected = new ByteArrayOutputStream();
        expected.write(("MSG " + subject + " " + sid + " " + payload.length + "\r\n").getBytes(StandardCharsets.UTF_8));
        expected.write(payload); expected.write("\r\n".getBytes(StandardCharsets.UTF_8));
        assertThat(output.received.toByteArray()).isEqualTo(expected.toByteArray());
        assertThat(output.writes).isEqualTo(1);
    }

    @Test void unexpectedResponseWriteFailurePropagates() {
        IOException failure = new IOException("PUBLIC_SYNTHETIC_UNEXPECTED_WRITE");
        OutputStream output = new OutputStream() {
            @Override public void write(int value) throws IOException { throw failure; }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Peer.writeResponse(output, "wrong_sid",
                "{\"id\":\"reviewed\"}".getBytes(StandardCharsets.UTF_8))).isSameAs(failure);
    }

    /** Exposure-boundary double; no claim that a TCP write is atomic. */
    static final class FirstWriteThenClosed extends OutputStream {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        int writes;
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            if (writes++ != 0) throw new SocketException("PUBLIC_SYNTHETIC_PEER_CLOSED_AFTER_FIRST_WRITE");
            received.write(value, offset, length);
        }
        @Override public void write(int value) { throw new AssertionError("unexpected single-byte publication"); }
    }

    static final class Peer implements AutoCloseable {
        final ServerSocket server;
        final ExecutorService executor = Executors.newSingleThreadExecutor(task -> { var t = new Thread(task, "nats-test-peer"); t.setDaemon(true); return t; });
        final Future<?> task;
        Peer(String behavior) throws Exception {
            server = LoopbackTestListener.ipv4();
            task = executor.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2000);
                    var in = new BufferedInputStream(socket.getInputStream()); var out = socket.getOutputStream();
                    if (behavior.equals("tls_required")) {
                        out.write("INFO {\"tls_required\":true}\r\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        assertThat(in.read()).as("first client byte").isEqualTo(-1);
                        return;
                    }
                    out.write("INFO {}\r\n".getBytes(StandardCharsets.UTF_8)); out.flush();
                    line(in); String subscription = line(in); String publish = line(in);
                    if (!subscription.equals("SUB " + SUBJECT + " 1")) throw new IOException("wrong subscription");
                    int length = Integer.parseInt(publish.substring(publish.lastIndexOf(' ') + 1));
                    byte[] payload = in.readNBytes(length); line(in); line(in);
                    writeResponse(out, behavior, payload);
                } catch (Exception e) { throw new RuntimeException(e); }
            });
        }
        static void writeResponse(OutputStream output, String behavior, byte[] payload) throws Exception {
            // Complete the non-stall response before exposure; a TCP write is not claimed atomic.
            var response = behavior.equals("stall") ? null : new ByteArrayOutputStream();
            OutputStream out = response == null ? output : response;
            String subject = behavior.equals("wrong_subject") ? "other.subject" : SUBJECT;
            String sid = behavior.equals("wrong_sid") ? "2" : "1";
            byte[] echo = behavior.equals("wrong") ? "wrong".getBytes(StandardCharsets.UTF_8) : payload;
            if (behavior.equals("pong")) out.write("PONG\r\n".getBytes(StandardCharsets.UTF_8));
            else if (behavior.equals("error")) out.write("-ERR 'Permissions Violation'\r\n".getBytes(StandardCharsets.UTF_8));
            else if (behavior.equals("long_line")) out.write(("+OK " + "x".repeat(9000) + "\r\n").getBytes(StandardCharsets.UTF_8));
            else if (behavior.equals("oversized")) out.write(("MSG " + subject + " 1 2147483647\r\n").getBytes(StandardCharsets.UTF_8));
            else {
                int frameLength = behavior.equals("bad_utf8") ? 2 : echo.length;
                out.write(("MSG " + subject + " " + sid + " " + frameLength + "\r\n").getBytes(StandardCharsets.UTF_8));
                if (behavior.equals("stall")) { out.write('{'); out.flush(); Thread.sleep(500); }
                else if (behavior.equals("truncated")) out.write('{');
                else {
                    out.write(behavior.equals("bad_utf8") ? new byte[]{(byte)0xc3, (byte)0x28} : echo);
                    out.write((behavior.equals("bad_crlf") ? "xx" : "\r\n").getBytes(StandardCharsets.UTF_8));
                }
            }
            out.flush();
            if (response != null) { output.write(response.toByteArray()); output.flush(); }
        }
        int port() { return server.getLocalPort(); }
        void completed() throws Exception { task.get(3, TimeUnit.SECONDS); }
        public void close() throws Exception { server.close(); executor.shutdownNow(); }
        static String line(InputStream in) throws IOException {
            var bytes = new ByteArrayOutputStream(); int next;
            while ((next = in.read()) >= 0) { if (next == '\n') return bytes.toString(StandardCharsets.UTF_8).strip(); if (next != '\r') bytes.write(next); }
            throw new EOFException();
        }
    }
}
