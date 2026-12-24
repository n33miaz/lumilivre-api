package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.config.CacheNames.READER_COUNT;
import static br.com.lumilivre.api.utils.TextUtils.blankToNull;
import static br.com.lumilivre.api.utils.TextUtils.stateCode;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.multipart.MultipartFile;

import br.com.lumilivre.api.dto.reader.ReaderListItem;
import br.com.lumilivre.api.dto.reader.ReaderPenaltySummaryResponse;
import br.com.lumilivre.api.dto.reader.ReaderRankingItem;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.AcademicModule;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Course;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.model.StudyShift;
import br.com.lumilivre.api.repository.AcademicModuleRepository;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.CourseRepository;
import br.com.lumilivre.api.repository.PasswordResetTokenRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.repository.StudyShiftRepository;
import br.com.lumilivre.api.security.Auditable;
import br.com.lumilivre.api.security.CustomUserDetails;
import br.com.lumilivre.api.service.infra.AfterCommit;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.service.infra.postalcode.PostalAddress;
import br.com.lumilivre.api.service.infra.postalcode.PostalCodeRouter;
import br.com.lumilivre.api.service.infra.storage.StorageBucket;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;
import br.com.lumilivre.api.utils.SortAllowlist;

@Service
public class ReaderService {

    private static final Logger log = LoggerFactory.getLogger(ReaderService.class);

    /**
     * Campos de ordenacao aceitos na listagem de leitores, traduzidos para o
     * caminho JPQL que as tres consultas entendem (alias {@code a}=Reader,
     * {@code c}=course). Sem isto, {@code ?sort=courseName} — o proprio nome do
     * campo em {@code ReaderListItem} — e qualquer campo desconhecido chegavam
     * ao Hibernate e viravam 500; a lista de livros ja passava por aqui, a de
     * leitores tinha ficado de fora. Desempate por matricula (unica) garante
     * ordem total e paginacao estavel.
     */
    private static final SortAllowlist LISTA_SORT = SortAllowlist.of(
            "registrationNumber", "registrationNumber",
            "fullName", "fullName",
            "courseName", "course.name",
            "readerCategory", "readerCategory",
            "email", "email",
            "phoneNumber", "phoneNumber",
            "penaltyCode", "penaltyCode",
            "birthDate", "birthDate");

    /** Os caches que contam leitores: o cadastro, a remoção e a importação limpam a mesma lista. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @CacheEvict(cacheNames = READER_COUNT, allEntries = true)
    private @interface EvictReaderCaches {
    }

    private final ReaderRepository readerRepository;
    private final CourseRepository courseRepository;
    private final AppUserRepository appUserRepository;
    private final StudyShiftRepository studyShiftRepository;
    private final AcademicModuleRepository academicModuleRepository;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;
    private final PostalCodeRouter postalCodeRouter;
    private final StorageProvider storageProvider;
    private final SettingsService settingsService;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final TransactionOperations transaction;
    private final int rankingMaxTop;

    private record RelatedEntities(Course course, StudyShift studyShift, AcademicModule academicModule) {
    }

    public ReaderService(ReaderRepository readerRepository, CourseRepository courseRepository,
            AppUserRepository appUserRepository, StudyShiftRepository studyShiftRepository,
            AcademicModuleRepository academicModuleRepository, EmailService emailService,
            PasswordEncoder passwordEncoder, PostalCodeRouter postalCodeRouter, StorageProvider storageProvider,
            SettingsService settingsService, PasswordResetTokenRepository passwordResetTokenRepository,
            TransactionOperations transaction,
            @Value("${lumilivre.readers.ranking-max-top:100}") int rankingMaxTop) {
        this.readerRepository = readerRepository;
        this.courseRepository = courseRepository;
        this.appUserRepository = appUserRepository;
        this.studyShiftRepository = studyShiftRepository;
        this.academicModuleRepository = academicModuleRepository;
        this.emailService = emailService;
        this.passwordEncoder = passwordEncoder;
        this.postalCodeRouter = postalCodeRouter;
        this.storageProvider = storageProvider;
        this.settingsService = settingsService;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.transaction = transaction;
        this.rankingMaxTop = rankingMaxTop;
    }

    public Page<ReaderListItem> listarParaAdminV2(String texto, Pageable pageable) {
        Pageable ordenado = LISTA_SORT.sanitizeWithTotalOrder(pageable, "registrationNumber", "registrationNumber");
        if (texto == null || texto.isBlank()) {
            return readerRepository.findReaderListItems(ordenado);
        }
        return readerRepository.findReaderListItemsByText(texto, ordenado);
    }

    public Page<ReaderListItem> buscarAvancadoV2(String penalidadeStr, String matricula, String nome,
            String cursoNome, Integer turnoId, Integer moduloId, LocalDate dataNascimento,
            String email, String celular, Pageable pageable) {
        PenaltyCode penalidadeEnum = parseEnum(penalidadeStr, PenaltyCode.class);
        String nomeFiltro = criarFiltroLike(nome);
        String cursoNomeFiltro = criarFiltroLike(cursoNome);
        String emailFiltro = criarFiltroLike(email);
        Pageable ordenado = LISTA_SORT.sanitizeWithTotalOrder(pageable, "registrationNumber", "registrationNumber");

        return readerRepository.buscarAvancadoV2(
                penalidadeEnum, matricula, nomeFiltro, cursoNomeFiltro, turnoId, moduloId, dataNascimento,
                emailFiltro, celular, ordenado);
    }

    public Reader buscarPorMatricula(String matricula) {
        return readerRepository.findByRegistrationNumber(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));
    }

    @Cacheable(value = READER_COUNT)
    public long getContagemTotal() {
        return readerRepository.count();
    }

    /**
     * Totais globais por categoria de penalidade para os cartões da tela de
     * leitores. "block" agrega BLOQUEIO + BANIMENTO (a tela junta os dois num só
     * cartão) e "noPenalty" é derivado (total - demais), o que mantém REGISTRO no
     * balde de "sem penalidade" — exatamente como a tela categoriza cada linha.
     */
    public ReaderPenaltySummaryResponse getPenaltySummary() {
        long warning = readerRepository.countByPenaltyCode(PenaltyCode.WARNING);
        long suspension = readerRepository.countByPenaltyCode(PenaltyCode.SUSPENSION);
        long block = readerRepository.countByPenaltyCodeIn(List.of(PenaltyCode.BLOCK, PenaltyCode.BAN));
        long noPenalty = readerRepository.count() - warning - suspension - block;

        return new ReaderPenaltySummaryResponse(noPenalty, warning, suspension, block);
    }

    @Auditable(action = "READER_CREATED", targetParam = "#request.registrationNumber")
    @Transactional
    @EvictReaderCaches
    public Reader cadastrar(ReaderRequest request) {
        String matricula = blankToNull(request.getRegistrationNumber());
        if (matricula == null) {
            throw BusinessRuleException.ofKey("reader.form.error.registration-number.required");
        }
        if (readerRepository.existsByRegistrationNumber(matricula)) {
            throw BusinessRuleException.ofKey("reader.registration.already-registered");
        }

        String cpf = blankToNull(request.getCpf());
        if (cpf != null && readerRepository.existsByCpf(cpf)) {
            throw BusinessRuleException.ofKey("reader.cpf.already-registered");
        }

        Reader reader = new Reader();
        validarEmailLivre(reader, blankToNull(request.getEmail()));

        RelatedEntities relatedEntities = buscarEntidadesRelacionadas(request);

        mapearDtoParaEntidade(reader, request, relatedEntities);
        consultarCep(request.getPostalCode()).ifPresent(address -> applyAddress(reader, address));

        return reader.getEmail() == null ? readerRepository.save(reader) : salvarComContaNova(reader);
    }

    /**
     * Sem {@code @Transactional}, como a troca da foto: as conferências e a consulta
     * do CEP podem demorar e vêm antes da trava. A alteração parte do leitor lido de
     * novo, já travado.
     */
    @Auditable(action = "READER_UPDATED", targetParam = "#matricula")
    public Reader atualizar(String matricula, ReaderRequest request) {
        Reader lido = readerRepository.findByRegistrationNumber(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));

        String cpf = blankToNull(request.getCpf());
        if (cpf != null && !cpf.equals(lido.getCpf()) && readerRepository.existsByCpf(cpf)) {
            throw BusinessRuleException.ofKey("reader.cpf.already-in-use-by-other");
        }

        validarEmailLivre(lido, blankToNull(request.getEmail()));
        RelatedEntities relatedEntities = buscarEntidadesRelacionadas(request);
        Optional<PostalAddress> address = consultarCep(request.getPostalCode());

        return transaction.execute(status -> gravarEdicao(matricula, request, relatedEntities, address, lido));
    }

    /** Completar de novo um cadastro já apagado é permitido; gravar o que foi lido antes de ele ser apagado, não. */
    private Reader gravarEdicao(String matricula, ReaderRequest request, RelatedEntities relatedEntities,
            Optional<PostalAddress> address, Reader lido) {
        Reader reader = readerRepository.findByRegistrationNumberForUpdate(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));
        if (ReaderRecordsService.wasErased(reader.getFullName())
                && !ReaderRecordsService.wasErased(lido.getFullName())) {
            throw ReaderRecordsService.alreadyErased();
        }
        boolean semEmailAntes = blankToNull(reader.getEmail()) == null;

        manterPrimeiroAcessoAoCorrigirMatricula(reader, blankToNull(request.getRegistrationNumber()));
        mapearDtoParaEntidade(reader, request, relatedEntities);
        address.ifPresent(found -> applyAddress(reader, found));

        // NÃO resetar a senha ao editar o CPF (era um vetor de senha previsível).

        if (reader.getAppUser() == null && semEmailAntes && reader.getEmail() != null) {
            return salvarComContaNova(reader);
        }

        // A conta não existe sem e-mail: esvaziar o do cadastro mantém o endereço de acesso.
        if (reader.getAppUser() != null && reader.getEmail() != null
                && !reader.getEmail().equals(reader.getAppUser().getEmail())) {
            recusarContaAlterada(lido.getAppUser(), reader.getAppUser());
            reader.getAppUser().setEmail(reader.getEmail());
        }

        return readerRepository.save(reader);
    }

    /** O endereço de acesso só muda na conta que a edição leu: uma senha redefinida no meio recusa a troca. */
    private static void recusarContaAlterada(AppUser lida, AppUser atual) {
        if (lida != null && !Objects.equals(lida.getRowVersion(), atual.getRowVersion())) {
            throw new ObjectOptimisticLockingFailureException(AppUser.class, atual.getId());
        }
    }

    /** O endereço que já é do próprio leitor, no cadastro ou na conta, continua disponível para ele. */
    private void validarEmailLivre(Reader reader, String email) {
        if (email == null) {
            return;
        }
        AppUser appUser = reader.getAppUser();
        boolean mudaNoCadastro = !email.equalsIgnoreCase(reader.getEmail());
        boolean mudaNaConta = appUser == null ? mudaNoCadastro : !email.equalsIgnoreCase(appUser.getEmail());
        if ((mudaNoCadastro && readerRepository.existsByEmailIgnoreCase(email))
                || (mudaNaConta && appUserRepository.existsByEmailIgnoreCase(email))) {
            throw BusinessRuleException.ofKey("reader.email.already-in-use");
        }
    }

    /** O primeiro e-mail do leitor, no cadastro ou em uma edição, abre a conta e avisa a senha inicial. */
    private Reader salvarComContaNova(Reader reader) {
        reader.setAppUser(criarUsuarioParaLeitor(reader));
        Reader savedReader = readerRepository.save(reader);
        Locale locale = LocaleContextHolder.getLocale();
        AfterCommit.send(() -> emailService.enviarSenhaInicial(savedReader.getEmail(), savedReader.getFullName(),
                savedReader.getRegistrationNumber(), locale));
        return savedReader;
    }

    /**
     * O login reconhece a senha inicial comparando-a com a matrícula atual, e a
     * correção da matrícula desfaz essa comparação. Este é o único momento em que a
     * matrícula anterior ainda é conhecida, então a marca é gravada aqui.
     */
    private void manterPrimeiroAcessoAoCorrigirMatricula(Reader reader, String novaMatricula) {
        AppUser appUser = reader.getAppUser();
        if (novaMatricula == null || novaMatricula.equals(reader.getRegistrationNumber())
                || appUser == null || Boolean.TRUE.equals(appUser.getMustChangePassword())) {
            return;
        }
        if (passwordEncoder.matches(reader.getRegistrationNumber(), appUser.getPasswordHash())) {
            appUser.setMustChangePassword(true);
        }
    }

    @Auditable(action = "READER_DELETED", targetParam = "#matricula")
    @Transactional
    @EvictReaderCaches
    public void excluir(String matricula) {
        Reader reader = readerRepository.findByRegistrationNumber(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));

        if (reader.getAppUser() != null) {
            appUserRepository.delete(reader.getAppUser());
        }
        readerRepository.delete(reader);
    }

    /** Para a importação, que grava direto nos repositórios: chamar depois do commit. */
    @EvictReaderCaches
    public void limparCaches() {
        log.debug("Caches de leitores limpos");
    }

    @Auditable(action = "READER_PASSWORD_RESET", targetParam = "#matricula")
    @Transactional
    public void resetarSenha(String matricula) {
        AppUser appUser = appUserRepository.findByRegistrationNumberForUpdate(matricula)
                .orElseThrow(() -> readerRepository.existsByRegistrationNumber(matricula)
                        ? BusinessRuleException.ofKey("reader.no-app-user-linked")
                        : ResourceNotFoundException.ofKey("reader.not-found"));

        appUser.setPasswordHash(passwordEncoder.encode(matricula));
        // Reset volta para a matrícula → força troca no próximo login.
        appUser.setMustChangePassword(true);
        // O reset existe para recuperar a conta: nenhuma sessão aberta sobrevive a
        // ele, nem um link de redefinição pedido antes.
        appUser.revokeIssuedTokens();
        passwordResetTokenRepository.deleteByAppUserId(appUser.getId());
        appUserRepository.save(appUser);
    }

    // A foto e imagem de uma pessoa e a troca e governada por flag global
    // (reader_can_edit_avatar); auditar e o que torna a flag verificavel depois.
    //
    // Sem @Transactional: o envio pode levar segundos, e a conexao do banco so e
    // usada antes (conferir o leitor) e depois (gravar o endereco).
    @Auditable(action = "READER_AVATAR_UPDATED", targetParam = "#matricula")
    public void uploadFoto(String matricula, MultipartFile file) {
        // Defesa em profundidade: quando a permissão global está desligada,
        // um LEITOR não pode trocar a própria foto pelo app; ADMIN/BIBLIOTECARIO sempre podem.
        if (isSelfServiceReader() && !settingsService.isReaderCanEditAvatar()) {
            throw new AccessDeniedException("reader.avatar.edit-not-allowed");
        }

        if (!readerRepository.existsByRegistrationNumber(matricula)) {
            throw ResourceNotFoundException.ofKey("reader.not-found");
        }

        String novaUrl;
        try {
            novaUrl = storageProvider.upload(file, StorageBucket.AVATARS);
        } catch (Exception e) {
            throw BusinessRuleException.ofKey("reader.avatar.upload-failed");
        }

        String urlAnterior;
        try {
            urlAnterior = transaction.execute(status -> trocarFoto(matricula, novaUrl));
        } catch (RuntimeException e) {
            removerFoto(novaUrl);
            throw e;
        }
        removerFoto(urlAnterior);
    }

    /** Com a linha travada, cada troca recebe exatamente o endereço que substituiu. */
    private String trocarFoto(String matricula, String novaUrl) {
        Reader reader = readerRepository.findByRegistrationNumberForUpdate(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));
        if (ReaderRecordsService.wasErased(reader.getFullName())) {
            throw ReaderRecordsService.alreadyErased();
        }
        String anterior = reader.getAvatarUrl();
        reader.setAvatarUrl(novaUrl);
        readerRepository.save(reader);
        return anterior;
    }

    /** Limpeza: um arquivo que sobra no storage não desfaz a troca já gravada. */
    private void removerFoto(String url) {
        if (url == null) {
            return;
        }
        try {
            storageProvider.delete(url, StorageBucket.AVATARS);
        } catch (RuntimeException e) {
            log.warn("Reader photo left in the storage: {}", url, e);
        }
    }

    public List<ReaderRankingItem> gerarRankingLeitoresV2(int top, Integer cursoId, Integer moduloId, Integer turnoId) {
        int size = Math.min(top, rankingMaxTop);
        return readerRepository.findRankingItems(cursoId, moduloId, turnoId, org.springframework.data.domain.PageRequest.of(0, size))
                .getContent();
    }

    private RelatedEntities buscarEntidadesRelacionadas(ReaderRequest request) {
        if (settingsService.getLibraryType() == LibraryType.SCHOOL) {
            if (request.getCourseId() == null || request.getStudyShiftId() == null
                    || request.getAcademicModuleId() == null) {
                throw BusinessRuleException.ofKey("reader.academic-fields.required");
            }
        }

        Course course = request.getCourseId() == null ? null : courseRepository.findById(request.getCourseId())
                .orElseThrow(() -> ResourceNotFoundException.ofKey("course.not-found-with-id", request.getCourseId()));

        StudyShift studyShift = request.getStudyShiftId() == null ? null : studyShiftRepository.findById(request.getStudyShiftId())
                .orElseThrow(() -> ResourceNotFoundException.ofKey("metadata.study-shift.not-found"));

        AcademicModule academicModule = request.getAcademicModuleId() == null ? null : academicModuleRepository.findById(request.getAcademicModuleId())
                .orElseThrow(() -> ResourceNotFoundException.ofKey("metadata.academic-module.not-found"));

        return new RelatedEntities(course, studyShift, academicModule);
    }

    private void mapearDtoParaEntidade(Reader reader, ReaderRequest request, RelatedEntities relatedEntities) {
        String matricula = blankToNull(request.getRegistrationNumber());
        if (matricula != null) {
            reader.setRegistrationNumber(matricula);
        }
        reader.setFullName(blankToNull(request.getFullName()));
        reader.setCpf(blankToNull(request.getCpf()));
        reader.setBirthDate(request.getBirthDate());
        reader.setPhoneNumber(blankToNull(request.getPhoneNumber()));
        reader.setEmail(blankToNull(request.getEmail()));
        reader.setPostalCode(blankToNull(request.getPostalCode()));
        reader.setStreet(blankToNull(request.getStreet()));
        reader.setDistrict(blankToNull(request.getDistrict()));
        reader.setCity(blankToNull(request.getCity()));
        reader.setStateCode(stateCode(request.getStateCode()));
        reader.setStreetNumber(request.getStreetNumber());
        reader.setAddressComplement(blankToNull(request.getAddressComplement()));
        reader.setCourse(relatedEntities.course());
        reader.setStudyShift(relatedEntities.studyShift());
        reader.setAcademicModule(relatedEntities.academicModule());
        reader.setReaderCategory(blankToNull(request.getReaderCategory()));

        if (request.getPenaltyCode() != null) {
            if (request.getPenaltyCode().isBlank()) {
                reader.setPenaltyCode(null);
            } else {
                reader.setPenaltyCode(parseEnum(request.getPenaltyCode(), PenaltyCode.class));
            }
        }
    }

    private Optional<PostalAddress> consultarCep(String cep) {
        if (cep == null || cep.isBlank()) {
            return Optional.empty();
        }
        String cepLimpo = cep.replace("-", "").trim();
        if (cepLimpo.length() != 8) {
            return Optional.empty();
        }
        try {
            return postalCodeRouter.lookup(cepLimpo, "BR");
        } catch (Exception e) {
            // falha silenciosa: o cadastro continua sem autofill
            return Optional.empty();
        }
    }

    /** O que veio na requisição prevalece; a consulta só preenche o que faltou. */
    private void applyAddress(Reader reader, PostalAddress address) {
        if (address.street() == null) return;
        if (reader.getStreet() == null) reader.setStreet(blankToNull(address.street()));
        if (reader.getCity() == null) reader.setCity(blankToNull(address.city()));
        if (reader.getDistrict() == null) reader.setDistrict(blankToNull(address.district()));
        if (reader.getStateCode() == null) reader.setStateCode(blankToNull(address.regionCode()));
    }

    private AppUser criarUsuarioParaLeitor(Reader reader) {
        AppUser appUser = new AppUser();
        appUser.setEmail(reader.getEmail());
        appUser.setPasswordHash(passwordEncoder.encode(reader.getRegistrationNumber()));
        appUser.setRole(Role.READER);
        appUser.setReader(reader);
        // Senha inicial = matrícula (previsível) → força troca no primeiro acesso.
        appUser.setMustChangePassword(true);
        return appUser;
    }

    /** True quando o chamador autenticado é um LEITOR (self-service pelo app). */
    private boolean isSelfServiceReader() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && auth.getPrincipal() instanceof CustomUserDetails details
                && details.getAppUser().getRole() == Role.READER;
    }

    private <T extends Enum<T>> T parseEnum(String value, Class<T> enumClass) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(enumClass, value.toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String criarFiltroLike(String valor) {
        return (valor != null && !valor.isBlank()) ? "%" + valor + "%" : null;
    }
}
