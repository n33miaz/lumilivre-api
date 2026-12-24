package br.com.lumilivre.api.service.infra.storage;

import static br.com.lumilivre.api.service.infra.storage.TestPictures.ascii;
import static br.com.lumilivre.api.service.infra.storage.TestPictures.exif;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class PictureOnlyTest {

    private static final byte[] DETAILS = ascii("DETAILS");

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

        byte[] onlyOrientation = HexFormat.of().parseHex(
                "457869660000" + "4d4d002a00000008" + "0001" + "011200030000000100060000" + "00000000");
        assertThat(stored).isEqualTo(jpegWith(segment(0xE1, onlyOrientation)));
        assertThat(pixels(stored)).isEqualTo(pixels(photo));
        assertThat(PictureOnly.of(stored, StorageBucket.AVATARS)).isEqualTo(stored);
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
            "89504e470d0a1a0a0000000049454e4400000000", // sem IHDR
            "89504e470d0a1a0affffffff4948445200000000",
            "89504e470d0a1a0a7fffffff4948445200000000",
            "524946460400000057454250",                 // sem imagem
            "524946460000000057454250",
            "52494646ffffffff57454250",
            "524946460c0000005745425056503858ffffffff",
            "524946460c0000005745425056503858feffff7f",
            "524946460c000000574542505650385800000000",
            "524946460800000057454250565038" + "4c" })
    void aStructureThatCannotBeFollowedIsRefused(String hex) {
        assertRefused(HexFormat.of().parseHex(hex));
    }

    @Test
    void otherTypesGoOnUntouched() {
        byte[] gif = image("gif");
        byte[] pdf = ascii("%PDF-1.7\nDETAILS\n%%EOF");

        assertThat(PictureOnly.of(gif, StorageBucket.COVERS)).isSameAs(gif);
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
        return Stream.of(image("jpg"), image("png"), webpWith(0));
    }

    private static void assertRefused(byte[] bytes) {
        assertThatThrownBy(() -> PictureOnly.of(bytes, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Only raster image files");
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
