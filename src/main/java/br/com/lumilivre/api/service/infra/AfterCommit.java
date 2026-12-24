package br.com.lumilivre.api.service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Envio que só vale se a transação do chamador for gravada: uma conta desfeita não
 * pode ter a senha anunciada. Não passa pelo outbox porque a senha inicial ficaria
 * guardada em texto puro.
 */
public final class AfterCommit {

    private static final Logger log = LoggerFactory.getLogger(AfterCommit.class);

    private AfterCommit() {
    }

    /** Sem transação aberta o envio é imediato. A falha dele vai só para o log. */
    public static void send(Runnable message) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            sendSafely(message);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sendSafely(message);
            }
        });
    }

    private static void sendSafely(Runnable message) {
        try {
            message.run();
        } catch (RuntimeException e) {
            log.warn("Initial password message not sent: {}", e.getMessage());
        }
    }
}
