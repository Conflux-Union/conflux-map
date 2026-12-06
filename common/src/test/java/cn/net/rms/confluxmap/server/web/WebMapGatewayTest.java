package cn.net.rms.confluxmap.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class WebMapGatewayTest {
    @Test
    void readLineRejectsSlowHeaderStreamsPastTotalDeadline() {
        final InputStream trickle = new InputStream() {
            private int count;

            @Override
            public int read() throws IOException {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                count++;
                return count < 20 ? 'A' : '\n';
            }
        };
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50L);
        assertThrows(
            SocketTimeoutException.class,
            () -> WebMapGateway.readLine(trickle, 1024, deadline)
        );
    }

    @Test
    void readLineReadsNormalCrlfLinesWithinDeadline() throws IOException {
        final ByteArrayInputStream input = new ByteArrayInputStream(
            "GET /api/v1/servers HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)
        );
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        assertEquals("GET /api/v1/servers HTTP/1.1", WebMapGateway.readLine(input, 1024, deadline));
        assertEquals("Host: localhost", WebMapGateway.readLine(input, 1024, deadline));
        assertEquals("", WebMapGateway.readLine(input, 1024, deadline));
    }

    @Test
    void webSocketUpgradeRequiresMapPathKeyAndUpgradeConnectionToken() {
        final Map<String, String> valid = Map.of(
            "upgrade", "websocket",
            "connection", "keep-alive, Upgrade",
            "sec-websocket-key", "dGhlIHNhbXBsZSBub25jZQ=="
        );
        assertTrue(WebMapGateway.isWebSocketUpgradeRequest("/api/v1/map", valid));
        assertFalse(WebMapGateway.isWebSocketUpgradeRequest("/api/v1/manifest", valid));
        assertFalse(WebMapGateway.isWebSocketUpgradeRequest("/api/v1/map", Map.of(
            "upgrade", "websocket",
            "connection", "Upgrade"
        )));
        assertFalse(WebMapGateway.isWebSocketUpgradeRequest("/api/v1/map", Map.of(
            "upgrade", "websocket",
            "connection", "close",
            "sec-websocket-key", "dGhlIHNhbXBsZSBub25jZQ=="
        )));
    }

    @Test
    void switchingProtocolsStatusCheckMatchesOnlyHttp101() {
        assertTrue(WebMapGateway.isSwitchingProtocolsStatusLine("HTTP/1.1 101 Switching Protocols"));
        assertTrue(WebMapGateway.isSwitchingProtocolsStatusLine("HTTP/1.1 101"));
        assertFalse(WebMapGateway.isSwitchingProtocolsStatusLine("HTTP/1.1 1010 Weird"));
        assertFalse(WebMapGateway.isSwitchingProtocolsStatusLine("HTTP/1.1 403 Forbidden"));
        assertFalse(WebMapGateway.isSwitchingProtocolsStatusLine(null));
    }
}
