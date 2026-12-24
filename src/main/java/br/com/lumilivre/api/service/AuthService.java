package br.com.lumilivre.api.service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.PasswordPolicy;
import br.com.lumilivre.api.dto.auth.LoginResponse;
import br.com.lumilivre.api.dto.auth.ResetPasswordTokenRequest;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.PasswordResetToken;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.PasswordResetTokenRepository;
import br.com.lumilivre.api.security.JwtUtil;
import br.com.lumilivre.api.security.LoginAttemptService;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AuthService {

    // Hash BCrypt fixo e válido usado só para gastar o mesmo tempo de um
    // matches() real quando o usuário NÃO existe — iguala o timing e derrota a
    // enumeração de contas por tempo de resposta. (Não é credencial de ninguém.)
    private static final String DUMMY_HASH =
            "$2a$10$fHJ73JQxR0RhvAJVYA8ZtuoNyfup0aE1WML5B82x.VSkQigYppugK";

    // 30 min: tempo de abrir o e-mail e trocar a senha, curto o bastante para
    // que um link vazado numa caixa esquecida não sirva mais.
    static final int TOKEN_TTL_MINUTES = 30;

    private final AppUserRepository appUserRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final OutboxPublisherService outboxPublisher;
    private final MessageResolver messages;
    private final LoginAttemptService loginAttemptService;

    // O link de reset apontava para o domínio de produção cravado no código, o
    // que quebra qualquer ambiente que não seja ele (dev, staging, homologação).
    @Value("${app.public-url:https://www.lumilivre.com.br}")
    private String publicUrl;

    public LoginResponse login(String username, String password) {
        AuthenticatedLogin login = authenticate(username, password);
        return LoginResponse.builder()
                .id(login.appUser().getId())
                .email(login.appUser().getEmail())
                .role(login.appUser().getRole().name())
                .readerRegistrationNumber(
                        login.appUser().getReader() != null
                                ? login.appUser().getReader().getRegistrationNumber()
                                : null)
                .token(login.token())
                .initialPasswordChange(login.initialPassword())
                .guidedTourCompleted(Boolean.TRUE.equals(login.appUser().getGuidedTourCompleted()))
                .build();
    }

    private AuthenticatedLogin authenticate(String username, String password) {
        // Trava por conta antes de qualquer verificação de senha.
        if (loginAttemptService.isBlocked(username)) {
            throw new LockedException("auth.login.error.too-many-attempts");
        }

        Optional<AppUser> found = appUserRepository.findByEmailOrRegistrationNumber(username, username);
        if (found.isEmpty()) {
            // Roda um matches() dummy para gastar o mesmo tempo de um
            // login real (evita enumeração por timing). Resultado ignorado.
            passwordEncoder.matches(password, DUMMY_HASH);
            loginAttemptService.recordFailure(username);
            throw new BadCredentialsException("auth.login.error.invalid-credentials");
        }

        AppUser appUser = found.get();

        if (!passwordEncoder.matches(password, appUser.getPasswordHash())) {
            loginAttemptService.recordFailure(username);
            throw new BadCredentialsException("auth.login.error.invalid-credentials");
        }

        // Status só depois da senha conferir: quem não sabe a senha continua
        // recebendo "credenciais inválidas" e não descobre quais contas existem.
        assertAccountUsable(appUser);

        loginAttemptService.recordSuccess(username);

        requirePasswordChangeIfStillInitial(appUser, password);

        // A "primeira senha" vem da flag persistida, a mesma que o
        // MustChangePasswordFilter lê a cada requisição.
        boolean isInitialPassword = Boolean.TRUE.equals(appUser.getMustChangePassword());

        return new AuthenticatedLogin(appUser, issueToken(appUser), isInitialPassword);
    }

    /**
     * Leitor que ainda entra com a matrícula está no primeiro acesso, mesmo que a
     * conta não tenha a flag (importada antes de a importação marcá-la). Grava em
     * vez de só avisar o cliente, porque o bloqueio do servidor lê a conta. Não
     * confunde com senha escolhida: a {@link PasswordPolicy} recusa a matrícula.
     *
     * <p>A conta foi lida fora de transação, antes do BCrypt: a escrita é
     * condicional para não devolver ao banco uma cópia velha. Se a senha ou a
     * geração de tokens mudou nesse meio-tempo, a senha conferida pode não valer
     * mais e o login é recusado; quem tem a senha atual só precisa entrar de novo.
     */
    private void requirePasswordChangeIfStillInitial(AppUser appUser, String password) {
        if (appUser.getRole() != Role.READER
                || appUser.getReader() == null
                || Boolean.TRUE.equals(appUser.getMustChangePassword())
                || !password.equals(appUser.getReader().getRegistrationNumber())) {
            return;
        }
        int updated = appUserRepository.requirePasswordChange(
                appUser.getId(), appUser.getPasswordHash(), appUser.getTokenVersion());
        if (updated == 0) {
            throw new BadCredentialsException("auth.login.error.invalid-credentials");
        }
        appUser.setMustChangePassword(true);
    }

    /**
     * Emite um JWT novo carimbado com a geração de tokens atual da conta. Usado
     * no login e depois da troca de senha — que incrementa a geração e precisa
     * devolver um token válido por construção, senão o usuário sairia deslogado
     * do próprio dispositivo onde trocou a senha.
     */
    public String issueToken(AppUser appUser) {
        List<SimpleGrantedAuthority> authorities = List.of(
                new SimpleGrantedAuthority("ROLE_" + appUser.getRole().name()));

        User userDetails = new User(appUser.getEmail(), appUser.getPasswordHash(), authorities);
        int tokenVersion = appUser.getTokenVersion() != null ? appUser.getTokenVersion() : 0;
        return jwtUtil.generateToken(userDetails, tokenVersion);
    }

    /**
     * Conta desativada, bloqueada ou excluída não entra, mesmo com a senha certa.
     * {@link DisabledException} para os dois casos porque {@link LockedException}
     * já significa "trava temporária por tentativas" (429) neste projeto.
     */
    private void assertAccountUsable(AppUser appUser) {
        if (appUser.getDeletedAt() != null || !Boolean.TRUE.equals(appUser.getActive())) {
            throw new DisabledException("auth.login.error.account-disabled");
        }
        if (Boolean.TRUE.equals(appUser.getLocked())) {
            throw new DisabledException("auth.login.error.account-locked");
        }
    }

    /**
     * Emite um link de redefinição, se a conta existir. Sempre retorna sem erro.
     *
     * <p>Duas correções vivem aqui, e as duas eram graves.
     *
     * <p><b>Oráculo de enumeração.</b> O endpoint respondia 204 para endereço
     * inexistente e <b>500</b> para endereço de conta real (o SMTP falhava
     * dentro da transação). Isso é um oráculo limpo para colher contas válidas —
     * e destruía o motivo de existir a resposta genérica. Agora nenhum caminho
     * levanta exceção: existir ou não, e o e-mail sair ou não, dá o mesmo 204.
     *
     * <p><b>O token não era gravado.</b> O envio SMTP acontecia dentro desta
     * transação; {@code MailAuthenticationException} é {@code RuntimeException} e
     * derrubava tudo, então o token novo se perdia <i>e</i> a invalidação do
     * anterior (SEC-23) era desfeita — recuperação de senha simplesmente não
     * funcionava com SMTP ruim. O envio passa a ser um evento no
     * {@code outbox_event}, que é persistido nesta mesma transação (o link só
     * existe se o token existir) e entregue depois pelo publisher, com retry.
     *
     * <p>Fica um oráculo de <i>tempo</i> residual: conta existente paga dois
     * inserts. Não compensamos com trabalho falso porque o sinal é de poucos
     * milissegundos sobre a rede e o limite de 5 requisições por 10 minutos por
     * IP ({@code AuthRateLimitFilter}) impede a repetição que uma medição de
     * tempo confiável exigiria.
     */
    @Transactional
    public void solicitarResetSenha(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        Optional<AppUser> appUserOpt = appUserRepository.findByEmail(email);
        if (appUserOpt.isEmpty()) {
            return;
        }

        AppUser appUser = appUserOpt.get();
        String token = UUID.randomUUID().toString();

        // Um pedido novo invalida o anterior (SEC-23): dois links vivos ao
        // mesmo tempo dobram a janela de ataque e a tabela tem UNIQUE em
        // app_user_id, então o insert seguinte precisa da limpeza + flush.
        passwordResetTokenRepository.deleteByAppUserId(appUser.getId());
        passwordResetTokenRepository.flush();

        PasswordResetToken passwordResetToken = new PasswordResetToken(token, appUser, TOKEN_TTL_MINUTES);
        passwordResetTokenRepository.save(passwordResetToken);

        String linkReset = publicUrl + "/mudar-senha?token=" + token;
        String preferredLocale = appUser.getPreferredLocale() != null ? appUser.getPreferredLocale() : "pt-BR";
        Locale locale = Locale.forLanguageTag(preferredLocale);

        // O corpo guarda o link, não o texto: o publisher usa o template
        // dedicado de reset. Ver OutboxEvent.EventType.PASSWORD_RESET.
        outboxPublisher.publish(EventType.PASSWORD_RESET, appUser.getEmail(),
                messages.resolve("email.reset-password.subject", locale), linkReset, locale);
    }

    public boolean validarTokenReset(String token) {
        Optional<PasswordResetToken> tokenOpt = passwordResetTokenRepository.findByToken(token);
        return tokenOpt.isPresent() && !tokenOpt.get().isExpired();
    }

    @Transactional
    public void resetPasswordWithToken(ResetPasswordTokenRequest request) {
        // A conta é travada antes de o link ser lido: um reset da equipe que tenha
        // terminado nesse meio-tempo já o apagou.
        AppUser appUser = appUserRepository.findByResetTokenForUpdate(request.getToken())
                .orElseThrow(() -> BusinessRuleException.ofKey("auth.password-reset.error.token-invalid"));
        PasswordResetToken passwordResetToken = passwordResetTokenRepository.findByToken(request.getToken())
                .orElseThrow(() -> BusinessRuleException.ofKey("auth.password-reset.error.token-invalid"));

        if (passwordResetToken.isExpired()) {
            throw BusinessRuleException.ofKey("auth.password-reset.error.token-invalid");
        }

        PasswordPolicy.validate(
                request.getNewPassword(),
                passwordEncoder.matches(request.getNewPassword(), appUser.getPasswordHash()),
                personalDataOf(appUser));

        appUser.setPasswordHash(passwordEncoder.encode(request.getNewPassword()));
        // Senha escolhida pelo próprio usuário: a troca obrigatória deixa de valer.
        appUser.setMustChangePassword(false);
        // Quem chegou aqui provavelmente perdeu a conta para alguém; derrubar
        // todas as sessões é o ponto do reset.
        appUser.revokeIssuedTokens();
        appUserRepository.save(appUser);

        passwordResetTokenRepository.delete(passwordResetToken);
    }

    /**
     * Logout de verdade: empurra o corte de revogação e mata o token que o
     * cliente ainda tem em mãos. Sem isso, "sair" era só apagar o token do
     * navegador — o token continuava aceito até vencer.
     *
     * @return o e-mail da conta, para a trilha de acessos
     */
    @Transactional
    public String logout(String username) {
        AppUser appUser = appUserRepository.findByLoginForUpdate(username)
                .filter(account -> account.getDeletedAt() == null)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("user.logged-in-not-found"));

        appUser.revokeIssuedTokens();
        appUserRepository.save(appUser);
        return appUser.getEmail();
    }

    /**
     * Valores que a senha não pode reproduzir. Todos são conhecidos por quem
     * convive com o leitor (matrícula na carteirinha, nome na chamada).
     */
    static String[] personalDataOf(AppUser appUser) {
        Reader reader = appUser.getReader();
        if (reader == null) {
            return new String[] { appUser.getEmail() };
        }
        return new String[] {
                appUser.getEmail(),
                reader.getRegistrationNumber(),
                reader.getCpf(),
                reader.getEmail(),
                reader.getFullName()
        };
    }

    private record AuthenticatedLogin(AppUser appUser, String token, boolean initialPassword) {}
}
