package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.config.CacheNames.MOBILE_RECOMMENDATIONS;

import java.util.Collections;
import java.util.List;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.dto.book.BookCardResponse;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class RecommendationService {

    private static final int MAX_RECOMMENDATIONS = 10;

    private final LoanRepository loanRepository;
    private final BookRepository bookRepository;

    /**
     * Recomendacoes da home do app.
     *
     * <p>O banco devolve so os generos e os ids ja emprestados; nenhum emprestimo e
     * carregado, por maior que seja o historico.
     *
     * <p>A chave do cache e a matricula, ou seja, o proprio recurso: dois leitores
     * nunca compartilham entrada. Quem garante que o chamador pode pedir esta
     * matricula e o {@code @CanAccessReader} no controller — sem ele o cache
     * serviria a lista de outro leitor com toda a fidelidade.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = MOBILE_RECOMMENDATIONS, key = "#matricula")
    public List<BookCardResponse> recommendForReader(String matricula) {
        List<String> generos = loanRepository.findBorrowedGenreNames(matricula);

        if (generos.isEmpty()) {
            return bookRepository.findTopRated(PageRequest.of(0, MAX_RECOMMENDATIONS));
        }

        List<BookCardResponse> recomendacoes = bookRepository.findRecomendacoesPorGenero(
                generos,
                loanRepository.findBorrowedBookIds(matricula),
                PageRequest.of(0, MAX_RECOMMENDATIONS));

        if (recomendacoes.isEmpty()) {
            return bookRepository.findTopRated(PageRequest.of(0, MAX_RECOMMENDATIONS));
        }

        return Collections.unmodifiableList(recomendacoes);
    }
}
