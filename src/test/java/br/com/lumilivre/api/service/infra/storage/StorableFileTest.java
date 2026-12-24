package br.com.lumilivre.api.service.infra.storage;

import static br.com.lumilivre.api.service.infra.storage.TestPictures.ascii;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.image;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class StorableFileTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(StorableFile.class);
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void listen() {
        lines.start();
        logger.addAppender(lines);
    }

    @AfterEach
    void stopListening() {
        logger.detachAppender(lines);
    }

    /** A linha inteira é conferida: o nome e o conteúdo do arquivo não aparecem nela. */
    @ParameterizedTest
    @MethodSource("refusedFiles")
    void aRefusedFileLeavesItsReasonInTheLogOnce(MultipartFile file, StorageBucket bucket, String reason) {
        assertThatThrownBy(() -> StorableFile.of(file, bucket))
                .isInstanceOf(StorageException.class)
                .hasMessage(reason);

        assertThat(lines.list).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.WARN);
            assertThat(line.getFormattedMessage()).isEqualTo("File refused: bucket=" + bucket + ", reason=" + reason);
            assertThat(line.getThrowableProxy()).isNull();
        });
    }

    @Test
    void anAcceptedFileWritesNothingInTheLog() {
        StorableFile.of(file(image("jpg")), StorageBucket.AVATARS);
        StorableFile.of(file(image("png")), StorageBucket.COVERS);
        StorableFile.of(file(ascii("%PDF-1.7")), StorageBucket.THESES);

        assertThat(lines.list).isEmpty();
    }

    static Stream<Arguments> refusedFiles() {
        byte[] picture = image("jpg");
        String notAPicture = "Only raster image files (PNG, JPEG, WEBP, GIF) are allowed. SVG is not accepted.";
        MultipartFile unreadable = new MockMultipartFile("file", "PRIVATE.jpg", "image/jpeg", picture) {
            @Override
            public byte[] getBytes() throws IOException {
                throw new IOException("/tmp/PRIVATE.jpg");
            }
        };
        return Stream.of(
                Arguments.of(file(Arrays.copyOf(picture, picture.length - 2)), StorageBucket.AVATARS,
                        "The image is damaged or incomplete."),
                Arguments.of(file(ascii("<svg>PRIVATE</svg>")), StorageBucket.COVERS, notAPicture),
                Arguments.of(file(picture), StorageBucket.THESES, "Only PDF files are allowed for documents."),
                Arguments.of(file(new byte[0]), StorageBucket.THESES, "The file is empty."),
                Arguments.of(null, StorageBucket.AVATARS, "The file is empty."),
                Arguments.of(unreadable, StorageBucket.COVERS, "Could not read the uploaded file."));
    }

    private static MultipartFile file(byte[] content) {
        return new MockMultipartFile("file", "PRIVATE.jpg", "image/jpeg", content);
    }
}
