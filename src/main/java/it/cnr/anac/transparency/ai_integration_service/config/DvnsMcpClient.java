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

import io.modelcontextprotocol.client.McpSyncClient;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/**
 * Contenitore (non generico) del client MCP di DoveVannoINostriSoldi.
 * <p>
 * Viene definito in {@code refresh scope} da {@link DvnsMcpConfig}: a ogni
 * {@code /actuator/refresh} l'istanza corrente viene distrutta (e il client chiuso)
 * e alla prima richiesta successiva ne viene creata una nuova, che rilegge
 * {@code ai.mcp.dvns.enabled}. Quando il server e' disabilitato, o l'inizializzazione
 * fallisce, il contenitore e' vuoto.
 * <p>
 * Non e' {@code final} perche' il proxy del refresh scope e' basato su CGLIB.
 */
@Slf4j
public class DvnsMcpClient implements AutoCloseable {

    private final McpSyncClient client;

    DvnsMcpClient(McpSyncClient client) {
        this.client = client;
    }

    static DvnsMcpClient disabled() {
        return new DvnsMcpClient(null);
    }

    /** Il client MCP gia' inizializzato, oppure vuoto se il server non e' attivo. */
    public Optional<McpSyncClient> client() {
        return Optional.ofNullable(client);
    }

    @Override
    public void close() {
        if (client == null) {
            return;
        }
        try {
            client.closeGracefully();
        } catch (RuntimeException e) {
            log.warn("Errore nella chiusura del client MCP DoveVannoINostriSoldi", e);
        }
    }
}
