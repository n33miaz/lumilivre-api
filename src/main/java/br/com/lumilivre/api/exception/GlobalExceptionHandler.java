package br.com.lumilivre.api.exception;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.BookAvailabilityPolicy.BookAvailabilityViolationException;
import br.com.lumilivre.api.domain.policy.LoanPolicy.LoanPolicyViolationException;
import br.com.lumilivre.api.domain.policy.PasswordPolicy.PasswordPolicyViolationException;
import br.com.lumilivre.api.domain.policy.RequestApprovalPolicy.RequestApprovalViolationException;
import br.com.lumilivre.api.dto.common.ErrorResponse;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.exception.custom.MessageKeyedException;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.apache.tomcat.util.http.fileupload.FileUploadException;
import org.apache.tomcat.util.http.fileupload.MultipartStream.MalformedStreamException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@ControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** SQLSTATE de chave estrangeira recusada; o 23001 é o de RESTRICT a partir do PostgreSQL 18. */
    private static final Set<String> RECORD_IN_USE_STATES = Set.of("23503", "23001");

    /** SQLSTATE de valor ausente (23502) ou fora dos limites da coluna (23514). */
    private static final Set<String> INVALID_VALUE_STATES = Set.of("23502", "23514");

    /** SQLSTATE do {@code lock_timeout}, que o JdbcTemplate não classifica como trava. */
    private static final String LOCK_NOT_AVAILABLE_STATE = "55P03";

    private final MessageResolver messages;

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(
            MethodArgumentNotValidException ex, Locale locale, WebRequest request) {
        Map<String, String> violations = ex.getBindingResult().getFieldErrors().stream()
            .collect(Collectors.toMap(
                FieldError::getField,
                FieldError::getDefaultMessage,
                (a, b) -> a
            ));
        ErrorResponse body = ErrorResponse.builder()
            .status(HttpStatus.BAD_REQUEST.value())
            .error(messages.resolve("error.validation.title", locale))
            .message(messages.resolve("error.validation.message", locale))
            .path(extractPath(request))
            .correlationId(MDC.get("correlationId"))
            .violations(violations)
            .build();
        return ResponseEntity.badRequest()
            .header("Content-Language", locale.toLanguageTag())
            .body(body);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleResourceNotFound(
            ResourceNotFoundException ex, Locale locale, WebRequest request) {
        String msg = ex.hasI18nKey()
            ? messages.resolve(ex.getMessageKey(), locale, ex.getMessageArgs())
            : ex.getMessage();
        return errorResponse(HttpStatus.NOT_FOUND,
            messages.resolve("error.resource-not-found.title", locale), msg, locale, request);
    }

    @ExceptionHandler(BusinessRuleException.class)
    public ResponseEntity<ErrorResponse> handleBusinessRule(
            BusinessRuleException ex, Locale locale, WebRequest request) {
        String msg = ex.hasI18nKey()
            ? messages.resolve(ex.getMessageKey(), locale, ex.getMessageArgs())
            : ex.getMessage();
        return errorResponse(HttpStatus.BAD_REQUEST,
            messages.resolve("error.business-rule.title", locale), msg, locale, request);
    }

    /**
     * 400 com mensagem generica. {@code IllegalArgumentException} costuma vir de
     * dentro (parser, conversor, Hibernate) e carrega nome de tabela, coluna e
     * trecho de SQL na mensagem — devolver {@code getMessage()} cru entregava
     * isso ao cliente. O detalhe vai para o log com o mesmo correlationId que
     * volta na resposta, entao o suporte ainda cruza os dois.
     *
     * <p>Erro de entrada que o usuario precisa entender nao passa por aqui: usa
     * {@link BusinessRuleException} com chave i18n (ver a validacao do arquivo em
     * ImportService e o parse do multipart em ContentController).
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(
            IllegalArgumentException ex, Locale locale, WebRequest request) {
        log.warn("Requisicao invalida em {} [correlationId={}]: {}",
            extractPath(request), MDC.get("correlationId"), ex.toString());
        return errorResponse(HttpStatus.BAD_REQUEST,
            messages.resolve("error.invalid-request.title", locale),
            messages.resolve("error.invalid-request.message", locale), locale, request);
    }

    /**
     * Enum/UUID/data invalidos em query param ou path variable: 400, nao 500.
     * Caiam no handler generico e viravam "erro inesperado" — por exemplo
     * {@code ?status=BOGUS} em /api/loans/advanced. A mensagem do Spring nomeia a
     * classe do enum e lista os valores validos, entao nao volta na resposta.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex, Locale locale, WebRequest request) {
        log.warn("Parametro '{}' com valor invalido em {} [correlationId={}]",
            ex.getName(), extractPath(request), MDC.get("correlationId"));
        ErrorResponse body = ErrorResponse.builder()
            .status(HttpStatus.BAD_REQUEST.value())
            .error(messages.resolve("error.validation.title", locale))
            .message(messages.resolve("error.validation.message", locale))
            .path(extractPath(request))
            .correlationId(MDC.get("correlationId"))
            .violations(Map.of(ex.getName(), messages.resolve("error.parameter.invalid-value", locale)))
            .build();
        return ResponseEntity.badRequest()
            .header("Content-Language", locale.toLanguageTag())
            .body(body);
    }

    /**
     * Rota inexistente que passou pela cadeia de segurança: 404, nunca 500.
     *
     * <p>Uma URL desconhecida e protegida para em 401 no filtro, antes do
     * dispatcher. As liberadas por {@code permitAll} chegam até aqui e, sem este
     * handler, a {@code NoResourceFoundException} caía no genérico e virava 500 —
     * como acontecia em {@code /docs} e {@code /v3/api-docs} com o springdoc
     * desligado em produção.
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResource(
            NoResourceFoundException ex, Locale locale, WebRequest request) {
        return errorResponse(HttpStatus.NOT_FOUND,
            messages.resolve("error.resource-not-found.title", locale),
            messages.resolve("error.route-not-found.message", locale), locale, request);
    }

    /** Método HTTP inexistente na rota: 405, nunca 500 do handler genérico. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, Locale locale, WebRequest request) {
        ResponseEntity<ErrorResponse> response = errorResponse(HttpStatus.METHOD_NOT_ALLOWED,
            messages.resolve("error.method-not-allowed.title", locale),
            messages.resolve("error.method-not-allowed.message", locale), locale, request);
        if (ex.getSupportedHttpMethods() == null || ex.getSupportedHttpMethods().isEmpty()) {
            return response;
        }
        // Allow é obrigatório num 405 (RFC 9110).
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
            .headers(headers -> headers.setAllow(ex.getSupportedHttpMethods()))
            .header("Content-Language", locale.toLanguageTag())
            .body(response.getBody());
    }

    @ExceptionHandler({
        LoanPolicyViolationException.class,
        BookAvailabilityViolationException.class,
        RequestApprovalViolationException.class
    })
    public ResponseEntity<ErrorResponse> handlePolicyViolation(
            RuntimeException ex, Locale locale, WebRequest request) {
        String msg = ex instanceof MessageKeyedException keyed && keyed.hasI18nKey()
            ? messages.resolve(keyed.getMessageKey(), locale, keyed.getMessageArgs())
            : ex.getMessage();
        return errorResponse(HttpStatus.UNPROCESSABLE_ENTITY,
            messages.resolve("error.policy-violation.title", locale), msg, locale, request);
    }

    @ExceptionHandler(LockedException.class)
    public ResponseEntity<ErrorResponse> handleLocked(
            LockedException ex, Locale locale, WebRequest request) {
        // Conta temporariamente bloqueada por excesso de tentativas.
        ErrorResponse body = ErrorResponse.builder()
                .status(HttpStatus.TOO_MANY_REQUESTS.value())
                .error(messages.resolve("error.too-many-attempts.title", locale))
                .message(messages.resolve("error.too-many-attempts.message", locale))
                .path(extractPath(request))
                .correlationId(MDC.get("correlationId"))
                .build();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Content-Language", locale.toLanguageTag())
                .header("Retry-After", "900")
                .body(body);
    }

    /**
     * Senha fraca é erro de entrada do usuário, não conflito de estado: 400 com
     * a mensagem específica, para o formulário dizer o que corrigir.
     */
    @ExceptionHandler(PasswordPolicyViolationException.class)
    public ResponseEntity<ErrorResponse> handlePasswordPolicy(
            PasswordPolicyViolationException ex, Locale locale, WebRequest request) {
        return errorResponse(HttpStatus.BAD_REQUEST,
            messages.resolve("error.validation.title", locale),
            messages.resolve(ex.getMessageKey(), locale, ex.getMessageArgs()), locale, request);
    }

    /**
     * Conta desativada/bloqueada: a senha estava certa, o acesso é que foi
     * retirado. 403 em vez de 401 para o cliente não tentar renovar credencial.
     */
    @ExceptionHandler(DisabledException.class)
    public ResponseEntity<ErrorResponse> handleDisabledAccount(
            DisabledException ex, Locale locale, WebRequest request) {
        return errorResponse(HttpStatus.FORBIDDEN,
            messages.resolve("error.access-denied.title", locale),
            messages.resolve(ex.getMessage(), locale), locale, request);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ErrorResponse> handleAuthentication(
            AuthenticationException ex, Locale locale, WebRequest request) {
        return errorResponse(HttpStatus.UNAUTHORIZED,
            messages.resolve("error.unauthorized.title", locale),
            messages.resolve("error.unauthorized.message", locale), locale, request);
    }

    /**
     * O registro mudou entre a leitura e a escrita, ou o banco desfez a espera por uma
     * trava (deadlock ou tempo esgotado): nada foi gravado, e repetir o pedido parte
     * do estado atual. O {@code code} permite ao cliente oferecer a nova tentativa sem
     * depender do texto.
     */
    @ExceptionHandler({
        OptimisticLockingFailureException.class,
        PessimisticLockingFailureException.class,
        UncategorizedSQLException.class
    })
    public ResponseEntity<ErrorResponse> handleConcurrentChange(
            DataAccessException ex, Locale locale, WebRequest request) {
        if (ex instanceof UncategorizedSQLException && !LOCK_NOT_AVAILABLE_STATE.equals(sqlState(ex))) {
            return handleGlobal(ex, locale, request);
        }
        return codedResponse(HttpStatus.CONFLICT, "CONCURRENT_CHANGE",
            "error.business-rule.title", "error.invalid-request.message", locale, request);
    }

    /**
     * O banco recusou a gravação para não quebrar uma relação ou uma unicidade:
     * 409, porque o pedido é válido e o conflito é com o que já está gravado. Um valor
     * ausente ou fora dos limites é erro do próprio pedido, que não passa se for
     * repetido: 400. A mensagem do banco cita tabela e valores, então nem ela nem a
     * exceção vão para a resposta ou para este log. Erros da mesma família que não são
     * de restrição (SQLSTATE fora da classe 23, como texto longo demais) seguem como 500.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleRefusedConstraint(
            DataIntegrityViolationException ex, Locale locale, WebRequest request) {
        String state = sqlState(ex);
        if (state == null || !state.startsWith("23")) {
            return handleGlobal(ex, locale, request);
        }
        log.warn("Restricao do banco recusou {} [correlationId={}, sqlState={}]",
            extractPath(request), MDC.get("correlationId"), state);
        if (INVALID_VALUE_STATES.contains(state)) {
            return codedResponse(HttpStatus.BAD_REQUEST, "INVALID_VALUE",
                "error.invalid-request.title", "error.invalid-request.message", locale, request);
        }
        boolean inUse = RECORD_IN_USE_STATES.contains(state);
        return codedResponse(HttpStatus.CONFLICT, inUse ? "RECORD_IN_USE" : "DATA_CONFLICT",
            "error.data-conflict.title", inUse ? "error.record-in-use.message" : "error.data-conflict.message",
            locale, request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDenied(
            AccessDeniedException ex, Locale locale, WebRequest request) {
        return errorResponse(HttpStatus.FORBIDDEN,
            messages.resolve("error.access-denied.title", locale),
            messages.resolve("error.access-denied.message", locale), locale, request);
    }

    /** Corpo que não dá para ler (JSON quebrado, data ou enum inválido, corpo vazio): 400, nunca 500. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableBody(
            HttpMessageNotReadableException ex, Locale locale, WebRequest request) {
        return refusedRequest(ex, HttpStatus.BAD_REQUEST, HttpHeaders.EMPTY, locale, request);
    }

    /**
     * Ultimo recurso: 500 com mensagem generica e o stack trace no logger.
     *
     * <p>Era {@code ex.printStackTrace()}, que escrevia direto em System.err —
     * fora do appender, sem nivel, sem timestamp e, o que mais importa, sem o
     * correlationId. Sem ele nao havia como ligar o 500 que o usuario viu ao
     * stack trace no log.
     *
     * <p>Antes disso, o pedido que o Spring MVC recusa sai com o 4xx e os cabeçalhos
     * que a própria exceção carrega; um 5xx do framework segue como 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGlobal(
            Exception ex, Locale locale, WebRequest request) {
        if (ex instanceof org.springframework.web.ErrorResponse refused
                && refused.getStatusCode().is4xxClientError()) {
            return refusedRequest(ex, refused.getStatusCode(), refused.getHeaders(), locale, request);
        }
        if (ex instanceof MultipartException upload && isMalformedUpload(upload)) {
            return refusedRequest(ex, HttpStatus.BAD_REQUEST, HttpHeaders.EMPTY, locale, request);
        }
        log.error("Erro nao tratado em {} [correlationId={}]",
            extractPath(request), MDC.get("correlationId"), ex);
        return errorResponse(HttpStatus.INTERNAL_SERVER_ERROR,
            messages.resolve("error.internal.title", locale),
            messages.resolve("error.internal.message", locale), locale, request);
    }

    /** Sem causa, o pedido não é multipart; falha de disco ao guardar o envio continua sendo do servidor. */
    private static boolean isMalformedUpload(MultipartException ex) {
        Throwable root = ex.getRootCause();
        return root == null || root instanceof FileUploadException || root instanceof MalformedStreamException;
    }

    /** O texto da exceção cita classes, campos e valores: não vai para a resposta nem para o log. */
    private ResponseEntity<ErrorResponse> refusedRequest(
            Exception ex, HttpStatusCode status, HttpHeaders headers, Locale locale, WebRequest request) {
        log.warn("Pedido recusado em {} [correlationId={}, status={}]: {}",
            extractPath(request), MDC.get("correlationId"), status.value(), ex.getClass().getSimpleName());
        // Tipo fixo: num 406 o Accept do pedido não aceitaria nem o corpo do erro.
        return ResponseEntity.status(status)
            .headers(headers)
            .header("Content-Language", locale.toLanguageTag())
            .contentType(MediaType.APPLICATION_JSON)
            .body(errorResponse(status, messages.resolve("error.invalid-request.title", locale),
                messages.resolve("error.invalid-request.message", locale), locale, request).getBody());
    }

    private ResponseEntity<ErrorResponse> errorResponse(
            HttpStatusCode status, String error, String message, Locale locale, WebRequest request) {
        ErrorResponse body = ErrorResponse.builder()
            .status(status.value())
            .error(error)
            .message(message)
            .path(extractPath(request))
            .correlationId(MDC.get("correlationId"))
            .build();
        return ResponseEntity.status(status)
            .header("Content-Language", locale.toLanguageTag())
            .body(body);
    }

    /** Resposta com {@code code}, para o cliente decidir sem depender do texto. */
    private ResponseEntity<ErrorResponse> codedResponse(
            HttpStatus status, String code, String titleKey, String messageKey, Locale locale, WebRequest request) {
        ErrorResponse body = ErrorResponse.builder()
            .status(status.value())
            .error(messages.resolve(titleKey, locale))
            .message(messages.resolve(messageKey, locale))
            .path(extractPath(request))
            .correlationId(MDC.get("correlationId"))
            .code(code)
            .build();
        return ResponseEntity.status(status)
            .header("Content-Language", locale.toLanguageTag())
            .body(body);
    }

    private static String sqlState(DataAccessException ex) {
        return ex.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
    }

    private String extractPath(WebRequest request) {
        return request.getDescription(false).replace("uri=", "");
    }
}
