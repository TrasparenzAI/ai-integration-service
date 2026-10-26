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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.cloud.autoconfigure.RefreshAutoConfiguration;
import org.springframework.cloud.context.scope.refresh.RefreshScope;
import org.springframework.context.ApplicationContext;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Verifica l'attivazione dell'MCP server di DoveVannoINostriSoldi tramite
 * {@code ai.mcp.dvns.enabled}, la sua rilettura dopo un refresh dello scope
 * (equivalente di {@code /actuator/refresh}), che i suoi tool arrivino al
 * {@link SyncMcpToolCallbackProvider} usato dalla chat e che verso di esso non venga inviato
 * l'header {@code Authorization}, anche in presenza del {@link WebClient.Builder}
 * con filtro OAuth2 definito in {@code SecurityConfig}.
 * <p>
 * Il client MCP e' un vero {@code McpSyncClient} contro un server HTTP locale che
 * registra gli header ricevuti. Viene verificato anche che le risposte piu' grandi
 * del limite di default dei codec (256KB) vengano lette: il payload grande sta nella
 * risposta a {@code tools/list} e non in quella a {@code initialize}, che il client
 * MCP scrive per intero nel log (una riga da centinaia di KB rallenta di minuti
 * l'elaborazione dei log della CI GitHub).
 */
class DvnsMcpConfigTest {

    private static final String BEARER = "Bearer token-che-non-deve-uscire";

    private static final Pattern REQUEST_ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");

    /** Risposta piu' grande del limite di default dei codec (256KB). */
    private static final int LARGE_RESPONSE_SIZE = 512 * 1024;

    private final List<String> authorizationHeaders = new CopyOnWriteArrayList<>();

    private HttpServer server;

    private ApplicationContextRunner contextRunner;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/api/mcp", this::handle);
        server.start();
        contextRunner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RefreshAutoConfiguration.class))
                .withUserConfiguration(DvnsMcpConfig.class)
                // Equivalente del WebClient.Builder definito in SecurityConfig
                .withBean(WebClient.Builder.class, () -> WebClient.builder().filter((request, next) ->
                        next.exchange(ClientRequest.from(request).header("Authorization", BEARER).build())))
                .withPropertyValues(
                        "ai.mcp.dvns.url=http://localhost:" + server.getAddress().getPort(),
                        "ai.mcp.dvns.endpoint=/api/mcp",
                        "ai.mcp.dvns.request-timeout=5s");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void disabledByDefault() {
        contextRunner.run(context -> assertThat(dvns(context).client()).isEmpty());
    }

    @Test
    void explicitlyDisabledYieldsNoClient() {
        contextRunner.withPropertyValues("ai.mcp.dvns.enabled=false")
                .run(context -> assertThat(dvns(context).client()).isEmpty());
    }

    @Test
    void enabledServerReceivesNoAuthorizationHeader() {
        contextRunner.withPropertyValues("ai.mcp.dvns.enabled=true").run(context -> {
            assertThat(dvns(context).client()).isPresent();
            assertThat(authorizationHeaders).isNotEmpty().allMatch(String::isEmpty);
        });
    }

    @Test
    void refreshEnablesServerWhenPropertyChangesToTrue() {
        contextRunner.withPropertyValues("ai.mcp.dvns.enabled=false").run(context -> {
            assertThat(dvns(context).client()).isEmpty();

            // senza refresh il valore precedente resta in cache
            TestPropertyValues.of("ai.mcp.dvns.enabled=true").applyTo(context);
            assertThat(dvns(context).client()).isEmpty();

            context.getBean(RefreshScope.class).refreshAll();

            assertThat(dvns(context).client()).isPresent();
        });
    }

    @Test
    void refreshDisablesServerWhenPropertyChangesToFalse() {
        contextRunner.withPropertyValues("ai.mcp.dvns.enabled=true").run(context -> {
            assertThat(dvns(context).client()).isPresent();

            TestPropertyValues.of("ai.mcp.dvns.enabled=false").applyTo(context);
            context.getBean(RefreshScope.class).refreshAll();

            assertThat(dvns(context).client()).isEmpty();
        });
    }

    @Test
    void unreachableServerYieldsNoClientInsteadOfFailing() throws IOException {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        contextRunner.withPropertyValues(
                        "ai.mcp.dvns.enabled=true",
                        "ai.mcp.dvns.url=http://localhost:" + closedPort,
                        "ai.mcp.dvns.request-timeout=2s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(dvns(context).client()).isEmpty();
                });
    }

    /**
     * Il caso che in produzione dava "No ToolCallback found for tool name: list_datasets":
     * il flag passa a true con un refresh e i tool devono comparire nel provider della chat.
     */
    @Test
    void refreshAddsDvnsToolsToChatToolCallbackProvider() {
        contextRunner.withUserConfiguration(ChatConfig.class)
                .withBean(ChatClient.Builder.class, () -> ChatClient.builder(mock(ChatModel.class)))
                .withPropertyValues("ai.systemPrompt=base", "ai.mcp.dvns.enabled=false")
                .run(context -> {
                    assertThat(context.getBean(SyncMcpToolCallbackProvider.class).getToolCallbacks()).isEmpty();

                    TestPropertyValues.of("ai.mcp.dvns.enabled=true").applyTo(context);
                    context.getBean(RefreshScope.class).refreshAll();

                    assertThat(context.getBean(SyncMcpToolCallbackProvider.class).getToolCallbacks())
                            .singleElement()
                            .satisfies(callback -> assertThat(callback.getToolDefinition().name()).isEqualTo("large"));

                    TestPropertyValues.of("ai.mcp.dvns.enabled=false").applyTo(context);
                    context.getBean(RefreshScope.class).refreshAll();

                    assertThat(context.getBean(SyncMcpToolCallbackProvider.class).getToolCallbacks()).isEmpty();
                });
    }

    @Test
    void readsResponsesLargerThanDefaultCodecLimit() {
        contextRunner.withPropertyValues("ai.mcp.dvns.enabled=true").run(context -> {
            var client = dvns(context).client().orElseThrow();
            assertThat(client.listTools().tools()).singleElement()
                    .satisfies(tool -> assertThat(tool.description()).hasSize(LARGE_RESPONSE_SIZE));
        });
    }

    @Test
    void responsesOverMaxInMemorySizeAreNotRead() {
        contextRunner.withPropertyValues(
                        "ai.mcp.dvns.enabled=true",
                        "ai.mcp.dvns.max-in-memory-size=256KB",
                        "ai.mcp.dvns.request-timeout=2s")
                .run(context -> {
                    var client = dvns(context).client().orElseThrow();
                    assertThatThrownBy(client::listTools).isInstanceOf(RuntimeException.class);
                });
    }

    private static DvnsMcpClient dvns(ApplicationContext context) {
        return context.getBean(DvnsMcpConfig.CLIENT_BEAN_NAME, DvnsMcpClient.class);
    }

    private void handle(HttpExchange exchange) throws IOException {
        authorizationHeaders.add(
                exchange.getRequestHeaders().getOrDefault("Authorization", List.of("")).getFirst());
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            return;
        }
        var id = REQUEST_ID.matcher(body);
        if (!id.find()) {
            // notifiche (es. notifications/initialized)
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        String result = body.contains("\"tools/list\"")
                ? """
                {"tools":[{"name":"large","description":"%s","inputSchema":{"type":"object"}}]}"""
                .formatted("x".repeat(LARGE_RESPONSE_SIZE))
                : """
                {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},\
                "serverInfo":{"name":"test","version":"0.0.1"}}""";
        byte[] response = """
                {"jsonrpc":"2.0","id":%s,"result":%s}""".formatted(id.group(1), result)
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        try (var out = exchange.getResponseBody()) {
            out.write(response);
        }
    }

}
