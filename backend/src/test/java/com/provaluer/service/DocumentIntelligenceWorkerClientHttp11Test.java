package com.provaluer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DocumentIntelligenceWorkerClientHttp11Test {

    @Test
    void processDocumentUsesHttp11WithoutH2cUpgradeHeaderAndSendsToken() throws Exception {
        AtomicReference<String> seenProtocol = new AtomicReference<>();
        AtomicReference<String> seenUpgrade = new AtomicReference<>();
        AtomicReference<String> seenToken = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/process", exchange -> {
            seenProtocol.set(exchange.getProtocol());
            seenUpgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            seenToken.set(exchange.getRequestHeaders().getFirst("X-Worker-Token"));
            byte[] body = exchange.getRequestBody().readAllBytes();
            assertTrue(body.length > 0);
            String resp = """
                    {
                      "schema_version": "1.0",
                      "status": "COMPLETED",
                      "document_id": "10",
                      "job_id": "20",
                      "retryable": false,
                      "pages": [
                        {
                          "page_number": 1,
                          "raw_text": "Owner Name: Synthetic Test",
                          "average_confidence": 96.0,
                          "detected_scripts": ["LATIN"],
                          "tokens": []
                        }
                      ]
                    }
                    """;
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            DocumentIntelligenceWorkerClient client = new DocumentIntelligenceWorkerClient(new ObjectMapper());
            client.configureForTest("http://127.0.0.1:" + port, "synthetic-test-token");

            DocumentIntelligenceWorkerClient.WorkerResponse res = client.processDocument(
                    "%PDF-1.4 synthetic".getBytes(StandardCharsets.UTF_8),
                    "synthetic.pdf",
                    10L,
                    20L,
                    null
            );

            assertEquals("HTTP/1.1", seenProtocol.get());
            assertNull(seenUpgrade.get(), "HTTP/2 cleartext Upgrade header must not be sent to uvicorn");
            assertEquals("synthetic-test-token", seenToken.get());
            assertEquals("1.0", res.schemaVersion());
            assertEquals("COMPLETED", res.status());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void processDocumentMapsHttp400ToNonRetryableWorkerHttp400() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/process", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] out = "{\"detail\":\"bad request\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            DocumentIntelligenceWorkerClient client = new DocumentIntelligenceWorkerClient(new ObjectMapper());
            client.configureForTest("http://127.0.0.1:" + port, "synthetic-test-token");

            DocumentIntelligenceWorkerClient.WorkerClientException ex = assertThrows(
                    DocumentIntelligenceWorkerClient.WorkerClientException.class,
                    () -> client.processDocument(
                            "%PDF-1.4 synthetic".getBytes(StandardCharsets.UTF_8),
                            "synthetic.pdf",
                            10L,
                            20L,
                            null
                    )
            );
            assertEquals("WORKER_HTTP_400", ex.getErrorCode());
            assertFalse(ex.isRetryable());
        } finally {
            server.stop(0);
        }
    }
}

