/*
 * Copyright (C) 2025 Consiglio Nazionale delle Ricerche
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU Affero General Public License as
 *     published by the Free Software Foundation, either version 3 of the
 *     License, or (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU Affero General Public License for more details.
 *
 *     You should have received a copy of the GNU Affero General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package it.cnr.anac.transparency.ai_integration_service.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Riavvio del server MCP con il client MCP reale (SDK e trasporto WebClient usati
 * dall'applicazione): il server simulato perde le sessioni e risponde 404 a quella vecchia.
 */
class McpSessionRetryTest {

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");

    /** Generazione del server: cambia a ogni "riavvio" e invalida le sessioni precedenti. */
    private final AtomicInteger generazione = new AtomicInteger(1);

    private final AtomicInteger chiamateTool = new AtomicInteger();

    private HttpServer server;

    private McpSyncClient client;

    @BeforeEach
    void avvia() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/mcp", exchange -> gestisci(exchange, generazione, ""));
        server.start();
        client = client(server);
        client.initialize();
    }

    private static McpSyncClient client(HttpServer server) {
        return McpClient.sync(WebClientStreamableHttpTransport.builder(WebClient.builder()
                        .baseUrl("http://localhost:" + server.getAddress().getPort()))
                        .endpoint("/mcp")
                        .build())
                .requestTimeout(Duration.ofSeconds(10))
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterEach
    void ferma() {
        client.closeGracefully();
        server.stop(0);
    }

    @Test
    void senzaRiprovaLaPrimaRichiestaDopoIlRiavvioFallisce() {
        riavviaServer();

        assertThatThrownBy(client::listTools)
                .satisfies(e -> assertThat(McpSessionRetry.sessioneMcpPersa(e)).isTrue());
    }

    @Test
    void elencoDeiToolDopoIlRiavvioDelServer() {
        SyncMcpToolCallbackProvider provider = SyncMcpToolCallbackProvider.builder().mcpClients(client).build();
        assertThat(provider.getToolCallbacks()).hasSize(1);

        riavviaServer();
        provider.invalidateCache();

        ToolCallback[] tool = McpSessionRetry.conRiprova("test", provider::getToolCallbacks);
        assertThat(tool).extracting(t -> t.getToolDefinition().name()).containsExactly("cerca");
    }

    @Test
    void chiamataDelToolDopoIlRiavvioDelServer() {
        ToolCallback cerca = SyncMcpToolCallbackProvider.builder().mcpClients(client).build().getToolCallbacks()[0];
        ToolResultStore store = new ToolResultStore(new ObjectMapper());
        String correlazione = store.createCorrelation();
        ToolCallback catturato = new CapturingToolCallback(cerca, store, correlazione);

        riavviaServer();

        assertThat(catturato.call("{}")).contains("risultato");
        assertThat(chiamateTool).hasValue(1);
    }

    @Test
    void elencoDeiToolConDueServerCheHannoPersoLaSessione() throws IOException {
        HttpServer secondoServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        AtomicInteger generazioneSecondo = new AtomicInteger(1);
        secondoServer.createContext("/mcp", exchange -> gestisci(exchange, generazioneSecondo, "dvns"));
        secondoServer.start();
        McpSyncClient secondoClient = client(secondoServer);
        try {
            secondoClient.initialize();
            SyncMcpToolCallbackProvider provider = SyncMcpToolCallbackProvider.builder()
                    .mcpClients(client, secondoClient).build();
            assertThat(provider.getToolCallbacks()).hasSize(2);

            riavviaServer();
            generazioneSecondo.incrementAndGet();
            provider.invalidateCache();

            ToolCallback[] tool = McpSessionRetry.conRiprova("test", provider::getToolCallbacks);
            assertThat(tool).extracting(t -> t.getToolDefinition().name())
                    .containsExactlyInAnyOrder("cerca", "dvns_cerca");
        } finally {
            secondoClient.closeGracefully();
            secondoServer.stop(0);
        }
    }

    @Test
    void riproveLimitate() {
        AtomicInteger tentativi = new AtomicInteger();

        assertThatThrownBy(() -> McpSessionRetry.conRiprova("test", () -> {
            tentativi.incrementAndGet();
            throw new RuntimeException(McpSessionRetry.SESSIONE_TERMINATA);
        })).hasMessage(McpSessionRetry.SESSIONE_TERMINATA);
        assertThat(tentativi).hasValue(1 + McpSessionRetry.RIPROVE);
    }

    @Test
    void altriErroriNonVengonoRipetuti() {
        AtomicInteger tentativi = new AtomicInteger();

        assertThatThrownBy(() -> McpSessionRetry.conRiprova("test", () -> {
            tentativi.incrementAndGet();
            throw new IllegalStateException("errore del tool");
        })).hasMessage("errore del tool");
        assertThat(tentativi).hasValue(1);
    }

    private void riavviaServer() {
        generazione.incrementAndGet();
    }

    /** Server MCP minimo: sessioni per generazione, 404 per una sessione di una generazione precedente. */
    private void gestisci(HttpExchange exchange, AtomicInteger generazione, String prefisso) throws IOException {
        String sessioneAttuale = prefisso + "sessione-" + generazione.get();
        String sessione = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        if ("GET".equals(exchange.getRequestMethod())) {
            // nessuno stream SSE dal server: la GET in background del client non deve poter
            // ricevere il 404 e riaprire la sessione da sola, al posto della richiesta del test
            rispondi(exchange, 405, null);
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            rispondi(exchange, sessione == null || sessione.equals(sessioneAttuale) ? 200 : 404, null);
            return;
        }
        String richiesta = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (richiesta.contains("\"method\":\"initialize\"")) {
            exchange.getResponseHeaders().add("Mcp-Session-Id", sessioneAttuale);
            rispondi(exchange, 200, risultato(richiesta, """
                    {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},
                     "serverInfo":{"name":"server-simulato","version":"1"}}"""));
        } else if (!sessioneAttuale.equals(sessione)) {
            rispondi(exchange, 404, null);
        } else if (richiesta.contains("\"method\":\"notifications/")) {
            rispondi(exchange, 202, null);
        } else if (richiesta.contains("\"method\":\"tools/list\"")) {
            rispondi(exchange, 200, risultato(richiesta, """
                    {"tools":[{"name":"%scerca","description":"Cerca","inputSchema":{"type":"object"}}]}"""
                    .formatted(prefisso.isEmpty() ? "" : prefisso + "_")));
        } else if (richiesta.contains("\"method\":\"tools/call\"")) {
            chiamateTool.incrementAndGet();
            rispondi(exchange, 200, risultato(richiesta, """
                    {"content":[{"type":"text","text":"risultato"}],"isError":false}"""));
        } else {
            rispondi(exchange, 200, risultato(richiesta, "{}"));
        }
    }

    private static String risultato(String richiesta, String result) {
        Matcher id = ID.matcher(richiesta);
        if (!id.find()) {
            throw new IllegalStateException("richiesta senza id: " + richiesta);
        }
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}";
    }

    private static void rispondi(HttpExchange exchange, int stato, String json) throws IOException {
        if (json == null) {
            exchange.sendResponseHeaders(stato, -1);
        } else {
            byte[] corpo = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(stato, corpo.length);
            exchange.getResponseBody().write(corpo);
        }
        exchange.close();
    }
}
