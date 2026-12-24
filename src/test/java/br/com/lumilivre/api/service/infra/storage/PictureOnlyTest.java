package br.com.lumilivre.api.service.infra.storage;

import static br.com.lumilivre.api.service.infra.storage.TestPictures.animatedGif;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.ascii;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.exif;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.frames;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.gifBlock;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.gifWith;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.image;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.join;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.jpegWith;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.pixels;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.pngChunk;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.pngWith;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.segment;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.webpChunk;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.webpWith;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Stream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class PictureOnlyTest {

    private static final byte[] DETAILS = ascii("DETAILS");
    /** O cabeçalho de um quadro VP8 de 1x1. */
    private static final byte[] LOSSY = HexFormat.of().parseHex("1002009d012a01000100");
    /** O EXIF gravado para a orientação 6. */
    private static final String ONLY_ORIENTATION =
            "457869660000" + "4d4d002a00000008" + "0001" + "011200030000000100060000" + "00000000";

    @ParameterizedTest
    @EnumSource(value = StorageBucket.class, names = { "COVERS", "AVATARS" })
    void jpegKeepsOnlyThePicture(StorageBucket bucket) throws Exception {
        byte[] photo = jpegWith(
                segment(0xE1, exif(1, ByteOrder.BIG_ENDIAN)),
                segment(0xE1, ascii("http://ns.adobe.com/xap/1.0/\0<x/>")),
                segment(0xE2, ascii("MPF\0DETAILS")),
                segment(0xED, DETAILS),
                segment(0xEE, DETAILS),
                segment(0xEF, DETAILS),
                segment(0xFE, DETAILS),
                segment(0xFE, new byte[0]));

        byte[] stored = PictureOnly.of(photo, bucket);

        assertThat(stored).isEqualTo(image("jpg"));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
    }

    @ParameterizedTest
    @ValueSource(strings = { "BIG_ENDIAN", "LITTLE_ENDIAN" })
    void jpegKeepsTheOrientationAndNothingElseOfTheExif(String order) throws Exception {
        byte[] photo = jpegWith(segment(0xE1, exif(6,
                "BIG_ENDIAN".equals(order) ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN)));

        byte[] stored = PictureOnly.of(photo, StorageBucket.AVATARS);

        assertThat(stored).isEqualTo(jpegWith(segment(0xE1, HexFormat.of().parseHex(ONLY_ORIENTATION))));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
        assertThat(PictureOnly.of(stored, StorageBucket.AVATARS)).isEqualTo(stored);
    }

    /** O endereço do próximo diretório, de 4 bytes, falta ou está cortado. */
    @ParameterizedTest
    @MethodSource("exifsWithoutTheFinalAddress")
    void jpegKeepsTheOrientationOfAnExifWithoutTheFinalAddress(byte[] exif) throws Exception {
        byte[] photo = jpegWith(segment(0xE1, exif));

        byte[] stored = PictureOnly.of(photo, StorageBucket.AVATARS);

        assertThat(stored).isEqualTo(jpegWith(segment(0xE1, HexFormat.of().parseHex(ONLY_ORIENTATION))));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
        assertThat(PictureOnly.of(stored, StorageBucket.AVATARS)).isEqualTo(stored);
    }

    @Test
    void jpegDropsAnOrientationCutBeforeTheEndOfItsEntry() {
        byte[] exif = exifWithoutFinalAddress(ByteOrder.BIG_ENDIAN, false, 0);

        for (int length = 0; length < exif.length; length++) {
            assertThat(PictureOnly.of(jpegWith(segment(0xE1, Arrays.copyOf(exif, length))), StorageBucket.AVATARS))
                    .isEqualTo(image("jpg"));
        }
    }

    /** Cada byte com cada valor possível: o arquivo é aceito ou recusado, sem outro erro. */
    @ParameterizedTest
    @MethodSource("exifsWithoutTheFinalAddress")
    void anAlteredPictureIsStoredOrRefused(byte[] exif) {
        byte[] photo = jpegWith(segment(0xE1, exif));

        for (int position = 0; position < photo.length; position++) {
            byte[] altered = photo.clone();
            for (int value = 0; value < 256; value++) {
                altered[position] = (byte) value;
                assertStoredOrRefused(altered);
            }
        }
        for (int length = 0; length < photo.length; length++) {
            assertStoredOrRefused(Arrays.copyOf(photo, length));
        }
    }

    /** O EXIF não faz parte da imagem: ilegível, sai sem impedir o envio. */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "4d4d002a",
            "4d4d002a00000000000101120003000000010006000000000000",
            "4d4d002a7fffffff000101120003000000010006000000000000",
            "4d4d002affffffff000101120003000000010006000000000000",
            "4d4d002a00000008ffff0112000300000001",
            "4d4d002a00000008000101120003000000010009000000000000",
            "4d4d002a00000008000101120004000000010006000000000000",
            "0000002a00000008000101120003000000010006000000000000" })
    void jpegDropsAnExifItCannotRead(String tiff) {
        byte[] photo = jpegWith(segment(0xE1, join(ascii("Exif\0\0"), HexFormat.of().parseHex(tiff))));

        assertThat(PictureOnly.of(photo, StorageBucket.AVATARS)).isEqualTo(image("jpg"));
    }

    @Test
    void jpegKeepsColourProfileAndAdobeSegment() {
        byte[] profile = segment(0xE2, ascii("ICC_PROFILE\0\1\1profile"));
        byte[] adobe = segment(0xEE, HexFormat.of().parseHex("41646f626500640000000001"));

        byte[] stored = PictureOnly.of(jpegWith(profile, segment(0xFE, DETAILS), adobe), StorageBucket.COVERS);

        assertThat(stored).isEqualTo(jpegWith(profile, adobe));
    }

    @Test
    void jpegWithSeveralScansStaysTheSame() throws Exception {
        byte[] photo = progressiveJpeg();

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @Test
    void jpegDropsABlockBetweenScans() throws Exception {
        byte[] photo = progressiveJpeg();
        int lastScan = photo.length - 1;
        while ((photo[lastScan] & 0xFF) != 0xFF || (photo[lastScan + 1] & 0xFF) != 0xDA) {
            lastScan--;
        }
        byte[] withBlock = join(Arrays.copyOf(photo, lastScan), segment(0xFE, DETAILS),
                Arrays.copyOfRange(photo, lastScan, photo.length));

        assertThat(PictureOnly.of(withBlock, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @ParameterizedTest
    @ValueSource(strings = { "ffffd012ffd9", "ffffffd712ffd9", "ff00ffd9", "ffffd9" })
    void jpegKeepsFillBytesInTheScan(String end) {
        byte[] jpeg = image("jpg");
        byte[] photo = join(Arrays.copyOf(jpeg, jpeg.length - 2), HexFormat.of().parseHex(end));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @Test
    void pngKeepsOnlyThePicture() throws Exception {
        byte[] gamma = pngChunk("gAMA", new byte[] { 0, 0, (byte) 0xB1, (byte) 0x8F });
        byte[] photo = pngWith(gamma, pngChunk("eXIf", DETAILS), pngChunk("tEXt", DETAILS),
                pngChunk("zTXt", DETAILS), pngChunk("iTXt", DETAILS), pngChunk("tIME", new byte[7]),
                pngChunk("tEXt", new byte[0]));

        byte[] stored = PictureOnly.of(photo, StorageBucket.COVERS);

        assertThat(stored).isEqualTo(pngWith(gamma));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
    }

    @ParameterizedTest
    @MethodSource("pngsWithoutWhatTheyNeed")
    void pngWithoutWhatItNeedsIsRefused(byte[] picture) {
        assertRefused(picture);
    }

    @Test
    void pngKeepsAnEmptyDataChunkAmongOthers() {
        byte[] photo = pngWith(pngChunk("IDAT", new byte[0]));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @Test
    void webpKeepsOnlyThePicture() {
        byte[] profile = webpChunk("ICCP", DETAILS);
        byte[] photo = webpWith(0x3C, profile, webpChunk("EXIF", DETAILS), webpChunk("XMP ", ascii("<x/>")));

        assertThat(PictureOnly.of(photo, StorageBucket.AVATARS)).isEqualTo(webpWith(0x30, profile));
    }

    @ParameterizedTest
    @MethodSource("cleanPictures")
    void aPictureWithoutBlocksStaysTheSame(byte[] picture) {
        assertThat(PictureOnly.of(picture, StorageBucket.COVERS)).isEqualTo(picture);
    }

    @ParameterizedTest
    @MethodSource("cleanPictures")
    void whatComesAfterThePictureIsLeftOut(byte[] picture) {
        assertThat(PictureOnly.of(join(picture, image("jpg"), DETAILS), StorageBucket.COVERS)).isEqualTo(picture);
    }

    /** Todos os cortes possíveis depois da assinatura. */
    @ParameterizedTest
    @MethodSource("cleanPictures")
    void aCutPictureIsRefused(byte[] picture) {
        for (int length = 12; length < picture.length; length++) {
            assertRefused(Arrays.copyOf(picture, length));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ffd8ffd9",                                 // sem imagem
            "ffd8ffff",                                 // só preenchimento
            "ffd8ffe10000ffd9",                         // tamanho zero
            "ffd8ffe10001ffd9",
            "ffd8ffe1ffffffd9",                         // maior que o arquivo
            "ffd8ffe100020000ffd9",                     // sem marcador
            "ffd8ffd8ffd9",
            "ffd8ffda000200ffd9",                       // sem o quadro que descreve a imagem
            "89504e470d0a1a0a0000000049454e4400000000", // sem IHDR
            "89504e470d0a1a0affffffff4948445200000000",
            "89504e470d0a1a0a7fffffff4948445200000000",
            "524946460400000057454250",                 // sem imagem
            "524946460000000057454250",
            "52494646ffffffff57454250",
            "524946460c0000005745425056503858ffffffff",
            "524946460c0000005745425056503858feffff7f",
            "524946460c000000574542505650385800000000",
            "524946460800000057454250565038" + "4c",
            "474946383961010001000000003b",             // sem imagem
            "47494638396101000100000000002c",           // bloco desconhecido
            "47494638396101000100000000" + "21fe05", // maior que o arquivo
            "47494638396101000100800000" + "0000" })
    void aStructureThatCannotBeFollowedIsRefused(String hex) {
        assertRefused(HexFormat.of().parseHex(hex));
    }

    /** Todo bloco que a lista não cita sai, conhecido ou não. */
    @ParameterizedTest
    @ValueSource(ints = { 0xE0, 0xE1, 0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xEB, 0xEC, 0xED, 0xEE,
            0xEF, 0xC8, 0xF0, 0xFD, 0xFE })
    void jpegDropsEveryOtherSegment(int marker) throws Exception {
        byte[] photo = jpegWith(segment(marker, DETAILS));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(image("jpg"));
    }

    @Test
    void jpegKeepsJfifWithoutItsThumbnail() throws Exception {
        byte[] jfif = HexFormat.of().parseHex("4a46494600" + "0102" + "0100480048");
        byte[] pixel = new byte[] { 1, 1 };
        byte[] jfxx = segment(0xE0, ascii("JFXX\0\u0010DETAILS"));
        byte[] plain = withoutJfif(image("jpg"));
        byte[] photo = insertAfterStart(plain, segment(0xE0, join(jfif, pixel, ascii("DET"), DETAILS)), jfxx);

        byte[] stored = PictureOnly.of(photo, StorageBucket.COVERS);

        assertThat(stored).isEqualTo(insertAfterStart(plain, segment(0xE0, join(jfif, new byte[2]))));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
    }

    @Test
    void jpegDropsAJfifThatIsTooShort() {
        byte[] photo = jpegWith(segment(0xE0, ascii("JFIF\0\1\1")));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(image("jpg"));
    }

    @Test
    void jpegKeepsOnlyTheFieldsOfTheAdobeSegment() {
        byte[] adobe = HexFormat.of().parseHex("41646f626500640000000001");

        assertThat(PictureOnly.of(jpegWith(segment(0xEE, join(adobe, DETAILS))), StorageBucket.COVERS))
                .isEqualTo(jpegWith(segment(0xEE, adobe)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "sBIT", "bKGD", "pHYs", "acTL", "fcTL",
            "fdAT", "PLTE" })
    void pngKeepsWhatChangesHowThePictureLooks(String type) {
        byte[] photo = pngWith(pngChunk(type, new byte[4]));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @ParameterizedTest
    @ValueSource(strings = { "eXIf", "tEXt", "zTXt", "iTXt", "tIME", "hIST", "sPLT", "caBX", "prVt", "zzZz" })
    void pngDropsEveryOtherChunk(String type) throws Exception {
        byte[] photo = pngWith(pngChunk(type, DETAILS));

        byte[] stored = PictureOnly.of(photo, StorageBucket.COVERS);

        assertThat(stored).isEqualTo(image("png"));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
    }

    @Test
    void pngWithAnUnknownCriticalChunkIsRefused() {
        assertRefused(pngWith(pngChunk("CgBI", DETAILS)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "EXIF", "XMP ", "META", "zzzz" })
    void webpDropsEveryOtherChunk(String type) {
        assertThat(PictureOnly.of(webpWith(0, webpChunk(type, DETAILS)), StorageBucket.COVERS)).isEqualTo(webpWith(0));
    }

    /** Cor, animação, EXIF e XMP anunciados sem estar no arquivo; a transparência está na imagem. */
    @Test
    void webpFlagsSayOnlyWhatIsInTheFile() {
        assertThat(PictureOnly.of(webpWith(0xFF), StorageBucket.COVERS)).isEqualTo(webpWith(0x10));
    }

    @ParameterizedTest
    @CsvSource({ "'VP8 ', 0", "'VP8 ', 9", "VP8L, 0", "VP8L, 4" })
    void webpWithAPictureShorterThanItsHeaderIsRefused(String type, int length) {
        assertRefused(webpAnimation(0, webpChunk(type, new byte[length])));
    }

    /** O bit de transparência do VP8L é só uma dica: a flag declarada fica. */
    @Test
    void webpKeepsTheDeclaredTransparencyOfALosslessPicture() {
        byte[] photo = webpAnimation(0x10, webpChunk("VP8L", HexFormat.of().parseHex("2f00000000")));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(photo);
    }

    @Test
    void webpDropsTheTransparencyFlagOfALossyPictureWithoutAlpha() {
        byte[] photo = webpAnimation(0x10, webpChunk("VP8 ", LOSSY));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS))
                .isEqualTo(webpAnimation(0, webpChunk("VP8 ", LOSSY)));
    }

    @Test
    void webpAnimationWithAFrameWithoutPictureIsRefused() {
        byte[] start = webpChunk("ANIM", new byte[6]);
        byte[] whole = frame(webpChunk("VP8 ", LOSSY));

        assertRefused(webpAnimation(0x02, start, whole, frame()));
        assertRefused(webpAnimation(0x02, start, frame(webpChunk("ALPH", new byte[3])), whole));
    }

    @Test
    void webpAnimationKeepsOnlyThePictureOfEachFrame() {
        byte[] start = webpChunk("ANIM", new byte[6]);
        byte[] alpha = webpChunk("ALPH", new byte[3]);
        byte[] lossy = webpChunk("VP8 ", LOSSY);
        byte[] clean = webpAnimation(0x12, start, frame(alpha, lossy), frame(lossy));
        byte[] photo = webpAnimation(0x1E, start, frame(alpha, lossy, webpChunk("zzzz", DETAILS)),
                webpChunk("zzzz", DETAILS), frame(webpChunk("EXIF", DETAILS), lossy), webpChunk("XMP ", DETAILS));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS)).isEqualTo(clean);
        assertThat(PictureOnly.of(clean, StorageBucket.COVERS)).isEqualTo(clean);
    }

    @Test
    void gifKeepsOnlyThePicture() throws Exception {
        byte[] photo = gifWith(gifBlock(0xFE, DETAILS), gifBlock(0x01, new byte[12], DETAILS),
                gifBlock(0xFF, ascii("XMP DataXMP"), DETAILS), gifBlock(0xFF, ascii("DETAILS1234"), DETAILS),
                gifBlock(0x77, DETAILS, DETAILS), gifBlock(0xFE));

        byte[] stored = PictureOnly.of(photo, StorageBucket.COVERS);

        assertThat(stored).isEqualTo(gifWith());
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
    }

    @ParameterizedTest
    @ValueSource(strings = { "NETSCAPE2.0", "ANIMEXTS1.0" })
    void gifKeepsTheNumberOfRepetitions(String application) {
        byte[] repetitions = { 1, 3, 0 };
        byte[] photo = gifWith(gifBlock(0xFF, ascii(application), repetitions, DETAILS));

        assertThat(PictureOnly.of(photo, StorageBucket.COVERS))
                .isEqualTo(gifWith(gifBlock(0xFF, ascii(application), repetitions)));
        assertThat(PictureOnly.of(gifWith(gifBlock(0xFF, ascii(application), DETAILS)), StorageBucket.COVERS))
                .isEqualTo(gifWith());
    }

    @Test
    void gifAnimationKeepsItsFramesAndTimes() throws Exception {
        byte[] clean = animatedGif();
        byte[] photo = animatedGif(gifBlock(0xFE, DETAILS));

        byte[] stored = PictureOnly.of(photo, StorageBucket.COVERS);

        assertThat(stored).isEqualTo(clean);
        assertThat(frames(stored)).hasDimensions(3, 40 * 24).isDeepEqualTo(frames(photo));
    }

    /** O texto simples sai, e o controle que era dele sai junto. */
    @Test
    void gifDropsTheControlBlockOfAPlainText() {
        byte[] control = gifBlock(0xF9, new byte[] { 1, 50, 0, 0 });
        byte[] text = gifBlock(0x01, new byte[12], DETAILS);
        byte[] repetitions = gifBlock(0xFF, ascii("NETSCAPE2.0"), new byte[] { 1, 0, 0 });
        byte[] comment = gifBlock(0xFE, DETAILS);

        assertThat(PictureOnly.of(gifWith(control, text), StorageBucket.COVERS)).isEqualTo(gifWith());
        assertThat(PictureOnly.of(gifWith(control, repetitions, comment, text), StorageBucket.COVERS))
                .isEqualTo(gifWith(repetitions));
        assertThat(PictureOnly.of(animatedGif(control, text), StorageBucket.COVERS)).isEqualTo(animatedGif());
    }

    @Test
    void gifKeepsTheControlBlockOfAnImage() {
        byte[] control = gifBlock(0xF9, new byte[] { 1, 50, 0, 0 });
        byte[] repetitions = gifBlock(0xFF, ascii("NETSCAPE2.0"), new byte[] { 1, 0, 0 });

        assertThat(PictureOnly.of(gifWith(control, gifBlock(0xFE, DETAILS), repetitions), StorageBucket.COVERS))
                .isEqualTo(gifWith(control, repetitions));
        assertThat(PictureOnly.of(animatedGif(gifBlock(0x01, new byte[12], DETAILS)), StorageBucket.COVERS))
                .isEqualTo(animatedGif());
    }

    @Test
    void otherTypesGoOnUntouched() {
        byte[] pdf = ascii("%PDF-1.7\nDETAILS\n%%EOF");

        assertThat(PictureOnly.of(pdf, StorageBucket.COVERS)).isSameAs(pdf);
    }

    @Test
    void aThesisIsNeverTouched() {
        byte[] pdf = ascii("%PDF-1.7\nDETAILS\n%%EOF");
        byte[] picture = jpegWith(segment(0xFE, DETAILS));

        assertThat(PictureOnly.of(pdf, StorageBucket.THESES)).isSameAs(pdf);
        assertThat(PictureOnly.of(picture, StorageBucket.THESES)).isSameAs(picture);
    }

    static Stream<byte[]> cleanPictures() {
        return Stream.of(image("jpg"), image("png"), webpWith(0),
                webpAnimation(0x02, webpChunk("ANIM", new byte[6]), frame(webpChunk("VP8 ", LOSSY))),
                image("gif"), animatedGif());
    }

    /** IHDR de outro tamanho, repetido, e imagem sem dados. */
    static Stream<byte[]> pngsWithoutWhatTheyNeed() {
        byte[] png = image("png");
        byte[] signature = Arrays.copyOf(png, 8);
        byte[] afterHeader = Arrays.copyOfRange(png, 33, png.length);
        return Stream.of(
                join(signature, pngChunk("IHDR", new byte[0]), afterHeader),
                join(signature, pngChunk("IHDR", new byte[12]), afterHeader),
                join(signature, pngChunk("IHDR", new byte[14]), afterHeader),
                pngWith(pngChunk("IHDR", Arrays.copyOfRange(png, 16, 29))),
                join(Arrays.copyOf(png, 33), pngChunk("IDAT", new byte[0]), pngChunk("IEND", new byte[0])));
    }

    static Stream<byte[]> exifsWithoutTheFinalAddress() {
        return Stream.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN).flatMap(order -> Stream.of(
                exifWithoutFinalAddress(order, false, 0),
                exifWithoutFinalAddress(order, true, 0),
                exifWithoutFinalAddress(order, false, 3)));
    }

    /** A orientação 6 na última entrada, depois da largura quando pedida, e o que sobrou do endereço. */
    private static byte[] exifWithoutFinalAddress(ByteOrder order, boolean width, int rest) {
        ByteBuffer tiff = ByteBuffer.allocate((width ? 34 : 22) + rest).order(order);
        tiff.put(ascii(order == ByteOrder.BIG_ENDIAN ? "MM" : "II")).putShort((short) 42).putInt(8);
        tiff.putShort((short) (width ? 2 : 1));
        if (width) {
            tiff.putShort((short) 0x0100).putShort((short) 3).putInt(1).putShort((short) 40).putShort((short) 0);
        }
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 6).putShort((short) 0);
        return join(ascii("Exif\0\0"), tiff.array());
    }

    private static void assertStoredOrRefused(byte[] bytes) {
        try {
            assertThat(PictureOnly.of(bytes, StorageBucket.COVERS)).hasSizeLessThanOrEqualTo(bytes.length + 4);
        } catch (StorageException e) {
            assertThat(e).hasMessage("The image is damaged or incomplete.");
        }
    }

    private static void assertRefused(byte[] bytes) {
        assertThatThrownBy(() -> PictureOnly.of(bytes, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessage("The image is damaged or incomplete.");
    }

    private static byte[] webpAnimation(int flags, byte[]... chunks) {
        return webpChunk("RIFF", join(ascii("WEBP"),
                webpChunk("VP8X", new byte[] { (byte) flags, 0, 0, 0, 0, 0, 0, 0, 0, 0 }), join(chunks)));
    }

    private static byte[] frame(byte[]... chunks) {
        return webpChunk("ANMF", join(new byte[16], join(chunks)));
    }

    /** O codificador do Java grava o JFIF logo depois do SOI. */
    private static byte[] withoutJfif(byte[] jpeg) {
        assertThat(Arrays.copyOfRange(jpeg, 2, 6)).isEqualTo(new byte[] { (byte) 0xFF, (byte) 0xE0, 0, 16 });
        return join(Arrays.copyOf(jpeg, 2), Arrays.copyOfRange(jpeg, 20, jpeg.length));
    }

    private static byte[] insertAfterStart(byte[] jpeg, byte[]... segments) {
        return join(Arrays.copyOf(jpeg, 2), join(segments), Arrays.copyOfRange(jpeg, 2, jpeg.length));
    }

    private static byte[] progressiveJpeg() throws Exception {
        BufferedImage picture = ImageIO.read(new java.io.ByteArrayInputStream(image("png")));
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var stream = ImageIO.createImageOutputStream(out)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(picture, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
