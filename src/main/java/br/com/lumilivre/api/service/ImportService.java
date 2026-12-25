package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.utils.TextUtils.blankToNull;
import static br.com.lumilivre.api.utils.TextUtils.stateCode;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import br.com.lumilivre.api.dto.book.BookCopyRequest;
import br.com.lumilivre.api.dto.book.BookRequest;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.CoverType;
import br.com.lumilivre.api.enums.EnumStatus;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.*;
import br.com.lumilivre.api.repository.*;
import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.utils.ExcelUtils;
import jakarta.persistence.Column;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.apache.poi.ss.usermodel.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);
    private static final int BATCH_SIZE = 50;
    /** Estrito: 31/02 é recusado em vez de virar o último dia de fevereiro. */
    private static final DateTimeFormatter DATA = DateTimeFormatter.ofPattern("dd/MM/uuuu")
            .withResolverStyle(ResolverStyle.STRICT);

    private final ReaderRepository leitorRepository;
    private final AppUserRepository usuarioRepository;
    private final CourseRepository courseRepository;
    private final StudyShiftRepository studyShiftRepository;
    private final AcademicModuleRepository academicModuleRepository;
    private final BookRepository livroRepository;
    private final BookCopyRepository exemplarRepository;
    private final DeweyClassificationRepository deweyClassificationRepository;
    private final PasswordEncoder passwordEncoder;
    private final MessageResolver messages;
    private final SettingsService settingsService;
    private final BookService bookService;
    private final ReaderService readerService;
    private final Validator validator;

    public ImportService(
            ReaderRepository leitorRepository,
            AppUserRepository usuarioRepository,
            CourseRepository courseRepository,
            StudyShiftRepository studyShiftRepository,
            AcademicModuleRepository academicModuleRepository,
            BookRepository livroRepository,
            BookCopyRepository exemplarRepository,
            DeweyClassificationRepository deweyClassificationRepository,
            PasswordEncoder passwordEncoder,
            MessageResolver messages,
            SettingsService settingsService,
            BookService bookService,
            ReaderService readerService,
            Validator validator) {
        this.leitorRepository = leitorRepository;
        this.usuarioRepository = usuarioRepository;
        this.courseRepository = courseRepository;
        this.studyShiftRepository = studyShiftRepository;
        this.academicModuleRepository = academicModuleRepository;
        this.livroRepository = livroRepository;
        this.exemplarRepository = exemplarRepository;
        this.deweyClassificationRepository = deweyClassificationRepository;
        this.passwordEncoder = passwordEncoder;
        this.messages = messages;
        this.settingsService = settingsService;
        this.bookService = bookService;
        this.readerService = readerService;
        this.validator = validator;
    }

    public String importar(String tipo, MultipartFile file) throws Exception {
        return importar(tipo, file, Locale.forLanguageTag("pt-BR"));
    }

    public String importar(String tipo, MultipartFile file, Locale locale) throws Exception {
        log.info("Iniciando importação unificada do tipo: {}", tipo);
        validarArquivo(file, locale);

        try {
            return switch (tipo.toLowerCase()) {
                case "leitor" -> importarLeitores(file, locale);
                case "livro" -> importarLivros(file, locale);
                case "exemplar" -> importarExemplares(file, locale);
                default -> throw new BusinessRuleException(
                        messages.resolve("import.error.type.invalid", locale, tipo));
            };
        } catch (BusinessRuleException e) {
            // Erro que o usuário tem que ler (tipo inválido, planilha fora do
            // formato): sai como 400 com a própria mensagem. Envolvê-lo no
            // Exception genérico abaixo o transformava num 500 opaco.
            throw e;
        } catch (Exception e) {
            log.error("Erro crítico durante importação do tipo {}: {}", tipo, e.getMessage(), e);
            throw new Exception(messages.resolve("import.error.failure", locale, e.getMessage()), e);
        }
    }

    // ==================== IMPORTAÇÃO DE LEITORES ===================

    protected String importarLeitores(MultipartFile file, Locale locale) throws Exception {
        Set<String> matriculasExistentes = leitorRepository.findAllMatriculas();
        Set<String> cpfsExistentes = leitorRepository.findAllCpfs();
        // Como o índice único, que não distingue maiúsculas de minúsculas.
        Set<String> emailsExistentes = Stream
                .concat(leitorRepository.findAllEmails().stream(), usuarioRepository.findAllEmails().stream())
                .map(ImportService::emailKey)
                .collect(Collectors.toSet());

        Map<Integer, Course> coursesMap = courseRepository.findAll().stream()
                .collect(Collectors.toMap(Course::getId, c -> c));
        Map<Integer, StudyShift> studyShiftsMap = studyShiftRepository.findAll().stream()
                .collect(Collectors.toMap(StudyShift::getId, t -> t));
        Map<Integer, AcademicModule> academicModulesMap = academicModuleRepository.findAll().stream()
                .collect(Collectors.toMap(AcademicModule::getId, m -> m));
        LibraryType libraryType = settingsService.getLibraryType();

        List<ErroImportacao> logErros = new ArrayList<>();
        List<Linha<Reader>> leitoresParaSalvar = lerLinhas(file, logErros, (celulas, chaves) -> {
            String matricula = celulas.texto("matricula");
            if (matricula.isBlank()) {
                throw BusinessRuleException.ofKey("import.error.registration.empty");
            }
            if (matriculasExistentes.contains(matricula)) {
                throw BusinessRuleException.ofKey("import.error.registration.already-exists", matricula);
            }

            Reader leitor = criarLeitor(celulas, coursesMap, studyShiftsMap, academicModulesMap, libraryType);
            if (leitor.getCpf() != null && cpfsExistentes.contains(leitor.getCpf())) {
                throw BusinessRuleException.ofKey("import.error.cpf.already-exists", leitor.getCpf());
            }
            String email = emailKey(leitor.getEmail());
            if (email != null && emailsExistentes.contains(email)) {
                throw BusinessRuleException.ofKey("import.error.email.already-linked", leitor.getEmail());
            }

            chaves.reservar(celulas.linha(),
                    new Chave("import.error.registration.duplicate-in-sheet", matricula, matricula),
                    new Chave("import.error.cpf.duplicate-in-sheet", leitor.getCpf(), leitor.getCpf()),
                    new Chave("import.error.email.duplicate-in-sheet", email, leitor.getEmail()));

            // Depois das chaves: a senha de uma linha repetida não precisa ser calculada.
            // Como no cadastro manual, a conta de acesso exige e-mail.
            if (leitor.getEmail() != null) {
                AppUser usuario = new AppUser();
                usuario.setEmail(leitor.getEmail());
                usuario.setPasswordHash(passwordEncoder.encode(leitor.getRegistrationNumber()));
                usuario.setRole(Role.READER);
                usuario.setReader(leitor);
                // Senha inicial = matrícula, como no cadastro manual → força troca no primeiro acesso.
                usuario.setMustChangePassword(true);
                leitor.setAppUser(usuario);
            }
            return leitor;
        });

        return salvarEmLotes(leitoresParaSalvar, leitorRepository, ImportService::semIdentidade,
                readerService::limparCaches, "import.entity.readers", logErros, locale);
    }

    private static void semIdentidade(Reader leitor) {
        leitor.setId(null);
        if (leitor.getAppUser() != null) {
            leitor.getAppUser().setId(null);
            leitor.getAppUser().setRowVersion(null);
        }
    }

    private static String emailKey(String email) {
        return email == null ? null : email.toLowerCase(Locale.ROOT);
    }

    private Reader criarLeitor(Celulas celulas, Map<Integer, Course> courses, Map<Integer, StudyShift> studyShifts,
            Map<Integer, AcademicModule> academicModules, LibraryType libraryType) {
        Reader leitor = new Reader();
        leitor.setRegistrationNumber(
                cabeNaColuna(Reader.class, "registrationNumber", "matricula", celulas.texto("matricula")));
        leitor.setFullName(doLeitor("fullName", "nome_completo", celulas.texto("nome_completo")));
        leitor.setCpf(doLeitor("cpf", "cpf", celulas.digitos("cpf")));
        leitor.setPhoneNumber(doLeitor("phoneNumber", "celular", celulas.digitos("celular")));
        leitor.setEmail(doLeitor("email", "email", celulas.opcional("email")));
        leitor.setBirthDate(celulas.data("data_nascimento"));

        leitor.setPostalCode(doLeitor("postalCode", "cep", celulas.digitos("cep")));
        leitor.setStreet(doLeitor("street", "logradouro", celulas.opcional("logradouro")));
        leitor.setDistrict(doLeitor("district", "bairro", celulas.opcional("bairro")));
        leitor.setCity(doLeitor("city", "localidade", celulas.opcional("localidade")));
        leitor.setStateCode(stateCode(celulas.texto("uf")));
        leitor.setStreetNumber(celulas.inteiro("numero_casa"));
        leitor.setAddressComplement(
                doLeitor("addressComplement", "complemento", celulas.opcional("complemento")));

        Stream.of("reader_category", "categoria").filter(celulas::temColuna).findFirst()
                .ifPresent(coluna -> leitor.setReaderCategory(
                        doLeitor("readerCategory", coluna, celulas.opcional(coluna))));

        Integer cursoId = celulas.inteiro("curso_id");
        Integer turnoId = celulas.inteiro("turno_id");
        Integer moduloId = celulas.inteiro("modulo_id");
        if (libraryType == LibraryType.SCHOOL
                && (cursoId == null || turnoId == null || moduloId == null)) {
            throw BusinessRuleException.ofKey("reader.academic-fields.required");
        }
        leitor.setCourse(buscar(courses, cursoId, "import.error.course.invalid"));
        leitor.setStudyShift(buscar(studyShifts, turnoId, "metadata.study-shift.not-found"));
        leitor.setAcademicModule(buscar(academicModules, moduloId, "metadata.academic-module.not-found"));

        return leitor;
    }

    private static <T> T buscar(Map<Integer, T> cadastrados, Integer id, String naoEncontrado) {
        if (id != null && !cadastrados.containsKey(id)) {
            throw BusinessRuleException.ofKey(naoEncontrado, id);
        }
        return cadastrados.get(id);
    }

    private String doLeitor(String campo, String coluna, String valor) {
        return comoNoFormulario(ReaderRequest.class, campo, coluna, valor);
    }

    /**
     * Confere o valor com as restrições que o formulário declara no campo. A falta e o tamanho
     * dizem a coluna da planilha; as outras restrições recusam com a mensagem do formulário.
     */
    private <F> String comoNoFormulario(Class<F> formulario, String campo, String coluna, String valor) {
        Set<ConstraintViolation<F>> violacoes = validator.validateValue(formulario, campo, valor);
        // Um texto vazio também é curto demais: a falta é o motivo que ajuda.
        if (violacoes.stream().anyMatch(violacao -> restricao(violacao) instanceof NotBlank)) {
            throw BusinessRuleException.ofKey("import.error.value.required", coluna);
        }
        violacoes.stream().findFirst().ifPresent(violacao -> {
            if (restricao(violacao) instanceof Size tamanho) {
                throw foraDoTamanho(coluna, tamanho.min(), tamanho.max());
            }
            String chave = violacao.getMessageTemplate().replaceAll("[{}]", "");
            throw BusinessRuleException.ofKey(chave, valor);
        });
        return valor;
    }

    private static Annotation restricao(ConstraintViolation<?> violacao) {
        return violacao.getConstraintDescriptor().getAnnotation();
    }

    /** Para o campo sem tamanho no formulário: o limite é o que a entidade declara para o banco. */
    private static String cabeNaColuna(Class<?> entidade, String atributo, String coluna, String valor) {
        int limite = Objects.requireNonNull(ReflectionUtils.findField(entidade, atributo))
                .getAnnotation(Column.class).length();
        if (valor != null && valor.codePointCount(0, valor.length()) > limite) {
            throw foraDoTamanho(coluna, 0, limite);
        }
        return valor;
    }

    private static BusinessRuleException foraDoTamanho(String coluna, int minimo, int maximo) {
        return BusinessRuleException.ofKey("import.error.value.length", coluna, minimo, maximo);
    }

    // ===================== IMPORTAÇÃO DE LIVROS =====================

    protected String importarLivros(MultipartFile file, Locale locale) throws Exception {
        List<ErroImportacao> logErros = new ArrayList<>();
        List<Linha<Book>> livrosParaSalvar = lerLinhas(file, logErros, (celulas, chaves) -> {
            String isbn = celulas.opcional("isbn");
            if (isbn != null && livroRepository.existsByIsbn(isbn)) {
                throw BusinessRuleException.ofKey("import.error.isbn.already-exists", isbn);
            }

            Book livro = criarLivro(celulas, isbn);
            chaves.reservar(celulas.linha(), new Chave("import.error.isbn.duplicate-in-sheet", isbn, isbn));
            return livro;
        });

        return salvarEmLotes(livrosParaSalvar, livroRepository, ImportService::semIdentidade,
                bookService::limparCaches, "import.entity.books", logErros, locale);
    }

    private static void semIdentidade(Book livro) {
        livro.setId(null);
        livro.setGenres(new HashSet<>());
    }

    private Book criarLivro(Celulas celulas, String isbn) {
        Book livro = new Book();
        livro.setIsbn(comoNoFormulario(BookRequest.class, "isbn", "isbn", isbn));
        livro.setTitle(comoNoFormulario(BookRequest.class, "title", "nome", celulas.texto("nome")));
        livro.setAuthor(cabeNaColuna(Book.class, "author", "autor", celulas.opcional("autor")));
        livro.setPublisher(cabeNaColuna(Book.class, "publisher", "editora",
                comoNoFormulario(BookRequest.class, "publisher", "editora", celulas.texto("editora"))));
        livro.setPublicationDate(celulas.data("data_lancamento"));
        BookService.validarDataLancamento(livro.getPublicationDate());
        livro.setPageCount(celulas.positivo("numero_paginas"));
        livro.setEdition(cabeNaColuna(Book.class, "edition", "edicao", celulas.opcional("edicao")));
        livro.setVolume(celulas.inteiro("volume"));
        livro.setSynopsis(celulas.opcional("sinopse"));
        livro.setCoverUrl(cabeNaColuna(Book.class, "coverUrl", "imagem", celulas.opcional("imagem")));
        livro.setAgeRating(celulas.opcao("classificacao_etaria", AgeRating.class, AgeRating.GENERAL));
        livro.setCoverType(celulas.opcao("tipo_capa", CoverType.class, CoverType.PAPERBACK));

        String cddCodigo = celulas.texto("cdd_codigo");
        if (cddCodigo.isBlank()) {
            throw BusinessRuleException.ofKey("import.error.dewey.required");
        }
        livro.setDeweyClassification(deweyClassificationRepository.findById(cddCodigo)
                .orElseThrow(() -> BusinessRuleException.ofKey("import.error.dewey.not-found", cddCodigo)));

        livro.setGenres(new HashSet<>());

        return livro;
    }

    // ===================== IMPORTAÇÃO DE EXEMPLARES =====================

    protected String importarExemplares(MultipartFile file, Locale locale) throws Exception {
        List<ErroImportacao> logErros = new ArrayList<>();
        List<Linha<BookCopy>> exemplaresParaSalvar = lerLinhas(file, logErros, (celulas, chaves) -> {
            String tombo = celulas.texto("tombo");
            if (tombo.isBlank()) {
                throw BusinessRuleException.ofKey("import.error.copy-code.empty");
            }
            if (exemplarRepository.existsByCopyCode(tombo)) {
                throw BusinessRuleException.ofKey("import.error.copy-code.already-exists", tombo);
            }

            BookCopy exemplar = criarExemplar(celulas, tombo);
            chaves.reservar(celulas.linha(),
                    new Chave("import.error.copy-code.duplicate-in-sheet", tombo, tombo));
            return exemplar;
        });

        return salvarEmLotes(exemplaresParaSalvar, exemplarRepository, exemplar -> exemplar.setId(null),
                bookService::limparCaches, "import.entity.copies", logErros, locale);
    }

    private BookCopy criarExemplar(Celulas celulas, String tombo) {
        String livroIdStr = celulas.texto("livro_id");
        if (livroIdStr.isBlank()) {
            throw BusinessRuleException.ofKey("import.error.book-id.required");
        }

        UUID livroId;
        try {
            livroId = UUID.fromString(livroIdStr);
        } catch (IllegalArgumentException e) {
            throw BusinessRuleException.ofKey("import.error.book-id.invalid-uuid", livroIdStr);
        }

        Book livro = livroRepository.findById(livroId)
                .orElseThrow(() -> BusinessRuleException.ofKey("import.error.book.not-found", livroId));

        BookCopy exemplar = new BookCopy();
        exemplar.setCopyCode(cabeNaColuna(BookCopy.class, "copyCode", "tombo", tombo));
        exemplar.setShelfLocation(cabeNaColuna(BookCopy.class, "shelfLocation", "localizacao_fisica",
                comoNoFormulario(BookCopyRequest.class, "physicalLocation", "localizacao_fisica",
                        celulas.texto("localizacao_fisica"))));
        exemplar.setStatus(celulas.opcao("status_livro", BookCopyStatus.class, BookCopyStatus.AVAILABLE));
        exemplar.setBook(livro);

        return exemplar;
    }

    // ===================== UTILITÁRIOS =====================

    /** Cada linha é lida sozinha: a que não serve vira um erro com o seu número, e as outras seguem. */
    private <T> List<Linha<T>> lerLinhas(MultipartFile file, List<ErroImportacao> erros,
            BiFunction<Celulas, ChavesReservadas, T> leitura) throws Exception {
        List<Linha<T>> aceitas = new ArrayList<>();
        ChavesReservadas chaves = new ChavesReservadas();

        try (InputStream is = file.getInputStream(); Workbook workbook = WorkbookFactory.create(is)) {
            Sheet sheet = workbook.getSheetAt(0);
            Map<String, Integer> headerMap = mapearCabecalhos(sheet.getRow(0));

            for (Row row : sheet) {
                if (row.getRowNum() == 0)
                    continue;
                int linhaNum = row.getRowNum() + 1;

                try {
                    aceitas.add(new Linha<>(linhaNum, leitura.apply(new Celulas(row, headerMap), chaves)));
                } catch (LinhaRepetida e) {
                    erros.add(new ErroImportacao(linhaNum, e.primeira, false, e.chave.repetida(), e.chave.exibido()));
                } catch (BusinessRuleException e) {
                    erros.add(new ErroImportacao(linhaNum, e.getMessageKey(), e.getMessageArgs()));
                } catch (Exception e) {
                    erros.add(new ErroImportacao(linhaNum, "import.error.generic", e.getMessage()));
                }
            }
        }
        return aceitas;
    }

    /**
     * Cada lote é uma transação. O lote que o banco recusa é refeito linha a linha,
     * cada uma na sua, para que só a linha ruim fique de fora. O {@code aposSalvar}
     * roda uma vez, com tudo já gravado, e só quando alguma linha foi salva.
     */
    private <T> String salvarEmLotes(List<Linha<T>> lista, JpaRepository<T, ?> repository, Consumer<T> semIdentidade,
            Runnable aposSalvar, String entityKey, List<ErroImportacao> erros, Locale locale) {
        int salvos = 0;
        Set<Integer> naoSalvas = new HashSet<>();
        for (int i = 0; i < lista.size(); i += BATCH_SIZE) {
            int fim = Math.min(i + BATCH_SIZE, lista.size());
            List<Linha<T>> lote = lista.subList(i, fim);
            try {
                repository.saveAll(lote.stream().map(Linha::entidade).toList());
                salvos += lote.size();
            } catch (Exception e) {
                log.warn("Lote de {} recusado, salvando linha a linha", entityKey, e);
                for (Linha<T> linha : lote) {
                    if (salvarLinha(linha, repository, semIdentidade, entityKey, erros)) {
                        salvos++;
                    } else {
                        naoSalvas.add(linha.numero());
                    }
                }
            }
        }
        if (salvos > 0) {
            aposSalvar.run();
        }
        erros.replaceAll(erro -> naoSalvas.contains(erro.primeira()) ? erro.semNenhumaSalva() : erro);
        return gerarResumo(entityKey, salvos, erros, locale);
    }

    /** A tentativa desfeita deixa um id na entidade, que faria dela a edição de uma linha inexistente. */
    private <T> boolean salvarLinha(Linha<T> linha, JpaRepository<T, ?> repository, Consumer<T> semIdentidade,
            String entityKey, List<ErroImportacao> erros) {
        try {
            semIdentidade.accept(linha.entidade());
            repository.save(linha.entidade());
            return true;
        } catch (Exception e) {
            log.error("Erro ao salvar a linha {} de {}", linha.numero(), entityKey, e);
            erros.add(new ErroImportacao(linha.numero(), "import.error.row-save-failed"));
            return false;
        }
    }

    private Map<String, Integer> mapearCabecalhos(Row headerRow) {
        Map<String, Integer> map = new HashMap<>();
        for (Cell cell : headerRow) {
            if (cell.getCellType() == CellType.STRING) {
                map.put(cell.getStringCellValue().trim().toLowerCase().replace(" ", "_"), cell.getColumnIndex());
            }
        }
        return map;
    }

    // Mensagem específica (arquivo vazio / formato errado) via BusinessRuleException:
    // o handler de IllegalArgumentException devolve texto genérico de propósito, e
    // aqui o usuário precisa saber exatamente o que corrigir na planilha.
    private void validarArquivo(MultipartFile file, Locale locale) {
        if (file == null || file.isEmpty())
            throw new BusinessRuleException(messages.resolve("import.error.file.empty", locale));
        if (!Objects.equals(file.getContentType(),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) {
            throw new BusinessRuleException(messages.resolve("import.error.file.invalid-format", locale));
        }
    }

    private String gerarResumo(String entityKey, int salvos, List<ErroImportacao> erros, Locale locale) {
        String entityLabel = messages.resolve(entityKey, locale);
        StringBuilder sb = new StringBuilder();
        sb.append(messages.resolve("email.import.summary", locale, entityLabel, salvos, erros.size()));
        if (!erros.isEmpty()) {
            sb.append(" Detalhes: ")
                    .append(erros.stream().limit(5)
                            .map(e -> e.toLocalizedString(messages, locale))
                            .collect(Collectors.joining("; ")));
            if (erros.size() > 5)
                sb.append("...");
        }
        return sb.toString();
    }

    private record Linha<T>(int numero, T entidade) {
    }

    /** Valor que não se repete na planilha; {@code valor} é o comparado e {@code exibido}, o da mensagem. */
    private record Chave(String repetida, String valor, String exibido) {
    }

    /**
     * As chaves das linhas aceitas. Reservar é o último passo que pode recusar uma linha:
     * a recusada não reserva nada, e a sua versão corrigida, mais abaixo, é aceita.
     */
    private static final class ChavesReservadas {

        private final Map<Map.Entry<String, String>, Integer> reservadas = new HashMap<>();

        void reservar(int linha, Chave... daLinha) {
            List<Map.Entry<String, String>> novas = new ArrayList<>();
            for (Chave chave : daLinha) {
                if (chave.valor() == null) {
                    continue;
                }
                Map.Entry<String, String> nova = Map.entry(chave.repetida(), chave.valor());
                if (reservadas.containsKey(nova)) {
                    throw new LinhaRepetida(chave, reservadas.get(nova));
                }
                novas.add(nova);
            }
            novas.forEach(nova -> reservadas.put(nova, linha));
        }
    }

    /** Guarda a linha que ficou com a chave, que ainda pode ser recusada ao gravar. */
    private static final class LinhaRepetida extends RuntimeException {

        private final transient Chave chave;
        private final int primeira;

        LinhaRepetida(Chave chave, int primeira) {
            super(chave.repetida());
            this.chave = chave;
            this.primeira = primeira;
        }
    }

    /** As células de uma linha. O valor que não pode ser lido recusa a linha, em vez de sumir ou virar outro. */
    private record Celulas(Row row, Map<String, Integer> colunas) {

        boolean temColuna(String coluna) {
            return colunas.containsKey(coluna);
        }

        int linha() {
            return row.getRowNum() + 1;
        }

        String opcional(String coluna) {
            return blankToNull(texto(coluna));
        }

        String texto(String coluna) {
            Cell cell = celula(coluna);
            if (temData(cell)) {
                // Fora de uma coluna de data, sairia o número de dias que a planilha guarda.
                throw invalido(coluna, cell.getLocalDateTimeCellValue().toLocalDate());
            }
            return switch (ExcelUtils.contentType(cell)) {
                case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
                case ERROR -> throw invalido(coluna, FormulaError.forInt(cell.getErrorCellValue()).getString());
                default -> ExcelUtils.getString(cell).trim();
            };
        }

        /** Só os dígitos: a pontuação é formato, mas uma letra indica que o valor é outro. */
        String digitos(String coluna) {
            String valor = texto(coluna);
            // O sinal e a casa decimal de um número também fazem dele outro valor.
            boolean numero = ExcelUtils.contentType(celula(coluna)) == CellType.NUMERIC;
            if (valor.chars().anyMatch(c -> numero ? !Character.isDigit(c) : Character.isLetter(c))) {
                throw invalido(coluna, valor);
            }
            return blankToNull(valor.replaceAll("\\D", ""));
        }

        Integer inteiro(String coluna) {
            String valor = texto(coluna);
            if (valor.isEmpty()) {
                return null;
            }
            try {
                return new BigDecimal(valor).intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw invalido(coluna, valor);
            }
        }

        /** O zero e os negativos passam no formulário e são recusados pelo banco. */
        Integer positivo(String coluna) {
            Integer valor = inteiro(coluna);
            if (valor != null && valor <= 0) {
                throw invalido(coluna, valor);
            }
            return valor;
        }

        LocalDate data(String coluna) {
            Cell cell = celula(coluna);
            if (temData(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            // Um número sem formato de data, como um ano sozinho, é recusado aqui como texto.
            String valor = texto(coluna);
            if (valor.isEmpty()) {
                return null;
            }
            try {
                return LocalDate.parse(valor, DATA);
            } catch (DateTimeParseException e) {
                throw invalido(coluna, valor);
            }
        }

        /** Aceita o nome, o código em português ou o rótulo da opção; a célula vazia fica com o padrão. */
        <T extends Enum<T> & EnumStatus> T opcao(String coluna, Class<T> opcoes, T padrao) {
            String valor = texto(coluna);
            if (valor.isEmpty()) {
                return padrao;
            }
            String codigo = valor.replace(' ', '_');
            return Arrays.stream(opcoes.getEnumConstants())
                    .filter(opcao -> opcao.name().equalsIgnoreCase(codigo)
                            || opcao.getPtBrCode().equalsIgnoreCase(codigo)
                            || opcao.getStatus().equalsIgnoreCase(valor))
                    .findFirst()
                    .orElseThrow(() -> invalido(coluna, valor));
        }

        private Cell celula(String coluna) {
            return row.getCell(colunas.get(coluna));
        }

        private static boolean temData(Cell cell) {
            return ExcelUtils.contentType(cell) == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell);
        }

        private static BusinessRuleException invalido(String coluna, Object valor) {
            return BusinessRuleException.ofKey("import.error.value.invalid", coluna, valor);
        }
    }

    /** {@code primeira} é a linha de que esta repete a chave, quando o erro é esse. */
    private record ErroImportacao(int linha, Integer primeira, boolean nenhumaSalva, String messageKey,
            Object... args) {

        ErroImportacao(int linha, String messageKey, Object... args) {
            this(linha, null, false, messageKey, args);
        }

        ErroImportacao semNenhumaSalva() {
            return new ErroImportacao(linha, primeira, true, messageKey, args);
        }

        String toLocalizedString(MessageResolver resolver, Locale locale) {
            String body = resolver.resolve(messageKey, locale, args);
            if (nenhumaSalva) {
                body = resolver.resolve("import.error.first-row-not-saved", locale, body, primeira);
            }
            return linha > 0 ? resolver.resolve("import.error.line", locale, linha, body) : body;
        }
    }
}
