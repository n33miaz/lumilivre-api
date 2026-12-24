-- ============================================================================
--  V12__job_run.sql
--  Ultimo dia em que cada job diario terminou bem.
--
--  O servidor dorme sem trafego e nenhum horario fixo e garantido: o job roda
--  quando a API esta no ar e este registro diz se o dia ja foi atendido. A
--  linha tambem serve de trava entre duas instancias.
-- ============================================================================

CREATE TABLE job_run (
    job_name        VARCHAR(50) NOT NULL,
    last_success_on DATE,
    last_success_at TIMESTAMPTZ,
    CONSTRAINT pk_job_run PRIMARY KEY (job_name)
);

ALTER TABLE job_run ENABLE ROW LEVEL SECURITY; ALTER TABLE job_run FORCE ROW LEVEL SECURITY;
