package br.com.lumilivre.api.dto.common;

import java.util.UUID;

/** Linha de uma contagem agrupada por id. */
public interface IdCount {

    UUID getId();

    long getTotal();
}
