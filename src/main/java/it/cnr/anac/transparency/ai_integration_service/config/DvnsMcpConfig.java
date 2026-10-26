/*
 * Copyright (C) 2025 Consiglio Nazionale delle Ricerche
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package it.cnr.anac.transparency.ai_integration_service.config;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.util.unit.DataSize;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Connessione all'MCP server pubblico di DoveVannoINostriSoldi (dati di finanza
 * pubblica, read-only, senza autenticazione), attivabile con {@code ai.mcp.dvns.enabled}.
 * <p>
 * Il flag viene riletto a ogni {@code /actuator/refresh}. Il client MCP non passa dalla
 * autoconfigurazione Spring AI, che costruisce i {@code McpSyncClient} una sola volta
 * all'avvio a partire dai {@code NamedClientMcpTransport} presenti in quel momento:
 * un transport ricreato dopo un refresh non genererebbe nessun client e i tool resterebbero
 * assenti. Il bean {@link DvnsMcpClient} e' invece sempre presente, in refresh scope, e
 * contiene il client (gia' inizializzato) solo quando il server e' abilitato. I suoi tool
 * vengono aggiunti da {@link ChatConfig#mcpToolCallbackProvider}, anch'esso in refresh scope.
 * <p>
 * Il transport usa un {@link WebClient} dedicato e non il {@link WebClient.Builder} di
 * {@code SecurityConfig}: in questo modo al servizio esterno non viene inviato nessun
 * token OAuth2 (ne' il JWT dell'utente ne' quello {@code client_credentials}).
 * <p>
 * Alcuni tool restituiscono risposte piu' grandi del limite di default dei codec
 * (256KB): oltre il limite la risposta viene scartata e la chiamata al tool resta
 * in attesa fino al request timeout. Il limite e' configurabile con
 * {@code ai.mcp.dvns.max-in-memory-size}.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class DvnsMcpConfig {

    public static final String CONNECTION_NAME = "dvns";

    static final String CLIENT_BEAN_NAME = "dvnsMcpClient";

    private final ApplicationContext applicationContext;

    @Bean(name = CLIENT_BEAN_NAME, destroyMethod = "close")
    @RefreshScope
    DvnsMcpClient dvnsMcpClient(
            @Value("${ai.mcp.dvns.enabled:false}") boolean enabled,
            @Value("${ai.mcp.dvns.url:}") String url,
            @Value("${ai.mcp.dvns.endpoint:}") String endpoint,
            @Value("${ai.mcp.dvns.max-in-memory-size:4MB}") String maxInMemorySize,
            @Value("${ai.mcp.dvns.request-timeout:20s}") String requestTimeout,
            ObjectProvider<JsonMapper> jsonMapperProvider) {

        if (!enabled) {
            return DvnsMcpClient.disabled();
        }

        var webClient = WebClient.builder()
                .baseUrl(url)
                .codecs(configurer -> configurer.defaultCodecs()
                        .maxInMemorySize((int) DataSize.parse(maxInMemorySize).toBytes()));

        var transport = WebClientStreamableHttpTransport.builder(webClient)
                .endpoint(endpoint)
                .jsonMapper(new JacksonMcpJsonMapper(jsonMapperProvider.getIfAvailable(JsonMapper::new)))
                .build();

        var client = McpClient.sync(transport)
                .requestTimeout(DurationStyle.detectAndParse(requestTimeout))
                .build();
        try {
            client.initialize();
        } catch (RuntimeException e) {
            // Un server esterno non raggiungibile non deve bloccare le richieste di chat:
            // i tool DVNS restano assenti fino al prossimo /actuator/refresh.
            log.error("MCP server DoveVannoINostriSoldi non raggiungibile ({}{}): tool non disponibili",
                    url, endpoint, e);
            try {
                client.closeGracefully();
            } catch (RuntimeException closeError) {
                log.debug("Errore nella chiusura del client MCP DoveVannoINostriSoldi", closeError);
            }
            return DvnsMcpClient.disabled();
        }
        log.info("MCP server DoveVannoINostriSoldi abilitato: {}{}", url, endpoint);
        return new DvnsMcpClient(client);
    }

    @EventListener(RefreshScopeRefreshedEvent.class)
    void onRefresh() {
        // il bean e' lazy: va invocato un metodo del proxy per ricrearlo subito, cosi'
        // un eventuale errore di connessione compare nel log del refresh e non alla prima chat
        boolean active = applicationContext.getBean(CLIENT_BEAN_NAME, DvnsMcpClient.class).client().isPresent();
        log.info("Refresh completato: MCP server DVNS attivo = {}", active);
    }
}
