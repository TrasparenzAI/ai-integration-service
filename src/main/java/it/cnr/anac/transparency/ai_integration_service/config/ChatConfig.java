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

import io.modelcontextprotocol.client.McpSyncClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
@RefreshScope
public class ChatConfig {

    @Value("${ai.systemPrompt}")
    String SYSTEM_PROMPT;

    @Value("${ai.mcp.dvns.system-prompt:}")
    String dvnsSystemPrompt;

    /**
     * Tool di tutti i client MCP: quelli creati all'avvio dall'autoconfigurazione Spring AI
     * piu' (se attivo) quello di DoveVannoINostriSoldi, che e' in refresh scope e quindi
     * segue {@code ai.mcp.dvns.enabled} a ogni {@code /actuator/refresh}.
     */
    @Bean
    @RefreshScope
    public SyncMcpToolCallbackProvider mcpToolCallbackProvider(ObjectProvider<List<McpSyncClient>> mcpClients,
                                                               DvnsMcpClient dvnsMcpClient) {
        var clients = new ArrayList<>(mcpClients.getIfAvailable(List::of));
        dvnsMcpClient.client().ifPresent(clients::add);
        return SyncMcpToolCallbackProvider.builder()
                .mcpClients(clients)
                .build();
    }

    @Bean
    @RefreshScope
    ChatClient chatClient(ChatClient.Builder chatClientBuilder, DvnsMcpClient dvnsMcpClient) {
        // Niente defaultToolCallbacks qui — li passiamo per request
        return chatClientBuilder
                .defaultSystem(systemPrompt(SYSTEM_PROMPT, dvnsMcpClient.client().isPresent(), dvnsSystemPrompt))
                .build();
    }

    /**
     * Aggiunge al system prompt la regola sull'uso dei tool di DoveVannoINostriSoldi
     * solo quando il relativo MCP server e' effettivamente collegato (flag attivo e
     * server raggiungibile al momento dell'ultimo refresh): altrimenti il modello riceverebbe
     * istruzioni su tool che non esistono.
     */
    static String systemPrompt(String basePrompt, boolean dvnsActive, String dvnsPrompt) {
        if (!dvnsActive || dvnsPrompt == null || dvnsPrompt.isBlank()) {
            return basePrompt;
        }
        return basePrompt + "\n" + dvnsPrompt;
    }
}
