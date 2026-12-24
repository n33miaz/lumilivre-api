package br.com.lumilivre.api.dto.reader;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Linha do ranking. Para um leitor, {@code registrationNumber} só vem na própria
 * linha e {@code me} diz qual é ela; para a equipe a matrícula vem em todas e
 * {@code me} não é enviado.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReaderRankingResponse(
        String registrationNumber,
        String fullName,
        long loanCount,
        Boolean me) {}
