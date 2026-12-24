package br.com.lumilivre.api.service.infra.storage;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;

/** Imagens pequenas montadas em memória, com os blocos que cada teste pedir. */
final class TestPictures {

    /** Um pixel, VP8L. */
    private static final byte[] WEBP_PIXEL =
            Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");

    private TestPictures() {
    }

    static byte[] image(String format) {
        BufferedImage image = new BufferedImage(40, 24, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 24; y++) {
            for (int x = 0; x < 40; x++) {
                image.setRGB(x, y, (x * 6) << 16 | (y * 10) << 8 | (x * y) % 256);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, format, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    static int[] pixels(byte[] bytes) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    /** Segmentos logo após o SOI. */
    static byte[] jpegWith(byte[]... segments) {
        return insert(image("jpg"), 2, segments);
    }

    static byte[] segment(int marker, byte[] payload) {
        return ByteBuffer.allocate(payload.length + 4)
                .put((byte) 0xFF).put((byte) marker).putShort((short) (payload.length + 2)).put(payload).array();
    }

    /** EXIF com a orientação entre a marca do aparelho e a posição. */
    static byte[] exif(int orientation, ByteOrder order) {
        ByteBuffer tiff = ByteBuffer.allocate(80).order(order);
        tiff.put(ascii(order == ByteOrder.BIG_ENDIAN ? "MM" : "II")).putShort((short) 42).putInt(8);
        tiff.putShort((short) 3);
        tiff.putShort((short) 0x010F).putShort((short) 2).putInt(7).putInt(60);
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        tiff.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(70);
        tiff.putInt(0);
        tiff.position(60);
        tiff.put(ascii("DEVICE"));
        return join(ascii("Exif\0\0"), tiff.array());
    }

    /** Blocos logo após o IHDR. */
    static byte[] pngWith(byte[]... chunks) {
        return insert(image("png"), 33, chunks);
    }

    static byte[] pngChunk(String type, byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(ascii(type));
        crc.update(data);
        return ByteBuffer.allocate(data.length + 12)
                .putInt(data.length).put(ascii(type)).put(data).putInt((int) crc.getValue()).array();
    }

    /** VP8X com as flags dadas, a imagem e os blocos no fim. */
    static byte[] webpWith(int flags, byte[]... chunks) {
        byte[] body = join(ascii("WEBP"), webpChunk("VP8X", new byte[] { (byte) flags, 0, 0, 0, 0, 0, 0, 0, 0, 0 }),
                Arrays.copyOfRange(WEBP_PIXEL, 12, WEBP_PIXEL.length), join(chunks));
        return webpChunk("RIFF", body);
    }

    static byte[] webpChunk(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length + (data.length & 1)).order(ByteOrder.LITTLE_ENDIAN)
                .put(ascii(type)).putInt(data.length).put(data).array();
    }

    /** Blocos logo antes do primeiro quadro, depois do cabeçalho e da tabela de cores. */
    static byte[] gifWith(byte[]... blocks) {
        byte[] gif = image("gif");
        return insert(gif, gifHeader(gif), blocks);
    }

    /** Extensão com um sub-bloco para cada parte. */
    static byte[] gifBlock(int label, byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x21);
        out.write(label);
        for (byte[] part : parts) {
            out.write(part.length);
            out.writeBytes(part);
        }
        out.write(0);
        return out.toByteArray();
    }

    /** Três quadros com tempos próprios e repetição sem fim, com os blocos dados antes de cada quadro. */
    static byte[] animatedGif(byte[]... blocks) {
        byte[] gif = image("gif");
        int header = gifHeader(gif);
        int start = header;
        while (gif[start] == 0x21) {
            start += 2;
            while (gif[start] != 0) {
                start += (gif[start] & 0xFF) + 1;
            }
            start++;
        }
        byte[] picture = Arrays.copyOfRange(gif, start, gif.length - 1);
        byte[] animation = join(Arrays.copyOf(gif, header),
                gifBlock(0xFF, ascii("NETSCAPE2.0"), new byte[] { 1, 0, 0 }));
        for (int i = 0; i < 3; i++) {
            animation = join(animation, join(blocks),
                    gifBlock(0xF9, new byte[] { 4, (byte) (10 * (i + 1)), 0, 0 }), picture);
        }
        return join(animation, new byte[] { 0x3B });
    }

    static int[][] frames(byte[] gif) throws IOException {
        ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
        try (var stream = ImageIO.createImageInputStream(new ByteArrayInputStream(gif))) {
            reader.setInput(stream);
            int[][] frames = new int[reader.getNumImages(true)][];
            for (int i = 0; i < frames.length; i++) {
                BufferedImage frame = reader.read(i);
                frames[i] = frame.getRGB(0, 0, frame.getWidth(), frame.getHeight(), null, 0, frame.getWidth());
            }
            return frames;
        } finally {
            reader.dispose();
        }
    }

    private static int gifHeader(byte[] gif) {
        return 13 + ((gif[10] & 0x80) == 0 ? 0 : 3 << (gif[10] & 7) + 1);
    }

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] insert(byte[] image, int at, byte[]... parts) {
        return join(Arrays.copyOf(image, at), join(parts), Arrays.copyOfRange(image, at, image.length));
    }
}
