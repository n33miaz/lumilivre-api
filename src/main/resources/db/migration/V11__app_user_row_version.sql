-- ============================================================================
--  V11__app_user_row_version.sql
--  Versao da linha de app_user, conferida a cada escrita da conta.
--
--  So acrescenta. O DEFAULT constante nao reescreve a tabela e atende a versao
--  anterior da API, que ainda pode estar no ar durante a troca: ela nao conhece
--  a coluna, insere sem ela e continua validando o schema.
-- ============================================================================

ALTER TABLE app_user
    ADD COLUMN row_version BIGINT NOT NULL DEFAULT 0;
