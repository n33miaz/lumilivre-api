-- ============================================================================
--  V10__unique_open_loan_per_copy.sql
--  Um exemplar so pode ter um emprestimo aberto (ACTIVE ou OVERDUE).
--
--  Se o banco ja tiver duplicados, a API sobe mesmo assim e nenhum dado muda:
--  o indice fica de fora e o log traz a consulta que lista os casos e o comando
--  para cria-lo depois da correcao, porque esta migration nao roda de novo.
-- ============================================================================

DO $$
BEGIN
    CREATE UNIQUE INDEX uq_loan_open_book_copy
        ON loan (book_copy_id)
        WHERE status IN ('ACTIVE', 'OVERDUE');
EXCEPTION
    WHEN unique_violation THEN
        RAISE WARNING USING MESSAGE =
            'Index uq_loan_open_book_copy was NOT created: some copies have more than one open loan. '
            'List them with: '
            'SELECT c.copy_code, l.id, l.status, l.borrowed_at, l.due_at FROM loan l '
            'JOIN book_copy c ON c.id = l.book_copy_id '
            'WHERE l.status IN (''ACTIVE'', ''OVERDUE'') AND l.book_copy_id IN '
            '(SELECT book_copy_id FROM loan WHERE status IN (''ACTIVE'', ''OVERDUE'') '
            'GROUP BY book_copy_id HAVING COUNT(*) > 1) ORDER BY c.copy_code, l.borrowed_at; '
            'After closing the extra loans, run: '
            'CREATE UNIQUE INDEX uq_loan_open_book_copy ON loan (book_copy_id) '
            'WHERE status IN (''ACTIVE'', ''OVERDUE'');';
END
$$;
