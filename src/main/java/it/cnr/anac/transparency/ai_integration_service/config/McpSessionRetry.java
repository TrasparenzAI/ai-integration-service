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

import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Ripete un'operazione verso i server MCP quando fallisce perché un server non riconosce più
 * la sessione, ad esempio dopo un suo riavvio.
 *
 * <p>In quel caso il server risponde 404 e l'SDK MCP invalida la sessione e ne apre una nuova,
 * ma fa fallire la richiesta in corso con "MCP session with server terminated". Al tentativo
 * successivo la richiesta usa la nuova sessione.</p>
 *
 * <p>Le riprove sono {@value #RIPROVE}: l'elenco dei tool interroga uno dopo l'altro tutti i
 * server MCP configurati (il principale e, se attivo, DVNS), che possono aver perso entrambi la
 * sessione; inoltre, con più richieste in volo sulla vecchia sessione, l'SDK può chiudere anche
 * la nuova sessione quando arriva un secondo 404 in ritardo. I tool del mcp-server sono di sola
 * lettura, quindi ripetere una chiamata già arrivata al server non ha effetti collaterali.</p>
 */
@Slf4j
public final class McpSessionRetry {

    /** Messaggio con cui l'SDK MCP fa fallire le richieste in corso quando la sessione viene chiusa. */
    static final String SESSIONE_TERMINATA = "MCP session with server terminated";

    /** Numero massimo di riprove dopo il primo tentativo. */
    static final int RIPROVE = 2;

    private McpSessionRetry() {
    }

    /**
     * Esegue l'operazione e, se fallisce per la sessione MCP persa, la ripete al massimo
     * {@value #RIPROVE} volte. Gli altri errori vengono propagati subito.
     */
    public static <T> T conRiprova(String operazione, Supplier<T> azione) {
        for (int riprova = 1; ; riprova++) {
            try {
                return azione.get();
            } catch (RuntimeException e) {
                if (riprova > RIPROVE || !sessioneMcpPersa(e)) {
                    throw e;
                }
                log.warn("{}: sessione MCP non più valida sul server, nuovo tentativo ({}/{}) con una nuova sessione",
                        operazione, riprova, RIPROVE);
            }
        }
    }

    /** Vero se l'errore, o una sua causa, indica che il server MCP non riconosce più la sessione. */
    static boolean sessioneMcpPersa(Throwable errore) {
        for (Throwable t = errore; t != null; t = t.getCause()) {
            if (t instanceof McpTransportSessionNotFoundException
                    || SESSIONE_TERMINATA.equals(t.getMessage())) {
                return true;
            }
            for (Throwable soppressa : t.getSuppressed()) {
                if (soppressa instanceof McpTransportSessionNotFoundException) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
