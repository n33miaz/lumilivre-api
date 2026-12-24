package br.com.lumilivre.api.service.infra.storage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Deixa num arquivo de imagem só o que faz parte da imagem: saem posição,
 * aparelho, data, textos e miniaturas. Os dados da imagem são copiados como
 * vieram, sem codificar de novo, então não há perda de qualidade.
 *
 * <p>JPEG, PNG e WEBP são reconhecidos pelos primeiros bytes; outro tipo segue
 * intacto. Uma estrutura que não dá para seguir até o fim da imagem é recusada.
 */
final class PictureOnly {

    private static final int EXIF_FLAG = 0x08;
    private static final int XMP_FLAG = 0x04;
    private static final int ORIENTATION_TAG = 0x0112;
    private static final int TYPE_SHORT = 3;

    private final byte[] in;
    /** Nunca passa do tamanho da entrada: o que se grava ocupa no máximo o que saiu. */
    private final byte[] out;
    private int read;
    private int written;

    private PictureOnly(byte[] in) {
        this.in = in;
        this.out = new byte[in.length];
    }

    static byte[] of(byte[] bytes, StorageBucket bucket) {
        if (bucket == StorageBucket.THESES) {
            return bytes;
        }
        if (matches(bytes, 0, "\u00FF\u00D8\u00FF")) {
            return new PictureOnly(bytes).jpeg();
        }
        if (matches(bytes, 0, "\u0089PNG\r\n\u001A\n")) {
            return new PictureOnly(bytes).png();
        }
        if (matches(bytes, 0, "RIFF") && matches(bytes, 8, "WEBP")) {
            return new PictureOnly(bytes).webp();
        }
        return bytes;
    }

    static StorageException invalidImage() {
        return new StorageException(
                "Only raster image files (PNG, JPEG, WEBP, GIF) are allowed. SVG is not accepted.");
    }

    private byte[] jpeg() {
        boolean scanSeen = false;
        boolean exifSeen = false;
        copy(2);
        while (true) {
            int marker = nextMarker();
            if (marker == 0xD9) {
                require(scanSeen);
                copy(2);
                return result();
            }
            // Abaixo de C0 e de D0 a D8 não há tamanho, e nenhum cabe fora dos dados da imagem.
            require(marker >= 0xC0 && (marker < 0xD0 || marker > 0xD8));
            requireAvailable(4);
            int length = (in[read + 2] & 0xFF) << 8 | in[read + 3] & 0xFF;
            require(length >= 2);
            int size = length + 2;
            requireAvailable(size);

            if (marker == 0xE1 && !exifSeen && matches(in, read + 4, "Exif\0\0")) {
                exifSeen = true;
                writeOrientation(orientation(read + 10, size - 10));
                read += size;
            } else if (keepsSegment(marker, read + 4)) {
                copy(size);
            } else {
                read += size;
            }
            if (marker == 0xDA) {
                scanSeen = true;
                copyScan();
            }
        }
    }

    /** Para no marcador; um 0xFF repetido antes dele é preenchimento. */
    private int nextMarker() {
        requireAvailable(2);
        require(in[read] == (byte) 0xFF);
        while (in[read + 1] == (byte) 0xFF) {
            read++;
            requireAvailable(2);
        }
        return in[read + 1] & 0xFF;
    }

    private boolean keepsSegment(int marker, int payload) {
        return switch (marker) {
            case 0xE2 -> matches(in, payload, "ICC_PROFILE\0");
            case 0xEE -> matches(in, payload, "Adobe");
            default -> marker != 0xFE && (marker < 0xE1 || marker > 0xEF);
        };
    }

    /** Dados comprimidos: vão até um marcador que não seja FF00 (byte 0xFF) nem RST0 a RST7. */
    private void copyScan() {
        int end = read;
        while (true) {
            require(end < in.length - 1);
            if (in[end] != (byte) 0xFF) {
                end++;
                continue;
            }
            int next = in[end + 1] & 0xFF;
            if (next != 0 && (next < 0xD0 || next > 0xD7)) {
                copy(end - read);
                return;
            }
            end += 2;
        }
    }

    /** Orientação gravada no EXIF, ou 1 (a normal) quando não há uma legível. */
    private int orientation(int start, int size) {
        if (size < 8) {
            return 1;
        }
        ByteBuffer tiff = ByteBuffer.wrap(in, start, size).slice();
        if (matches(in, start, "II*\0")) {
            tiff.order(ByteOrder.LITTLE_ENDIAN);
        } else if (!matches(in, start, "MM\0*")) {
            return 1;
        }
        int directory = tiff.getInt(4);
        if (directory < 8 || directory > size - 2) {
            return 1;
        }
        int entries = tiff.getShort(directory) & 0xFFFF;
        // Cada entrada tem 12 bytes, e o diretório acaba com um endereço de 4.
        int readable = Math.min(entries, (size - directory - 6) / 12);
        for (int i = 0; i < readable; i++) {
            int entry = directory + 2 + i * 12;
            if (tiff.getShort(entry) == ORIENTATION_TAG) {
                int value = tiff.getShort(entry + 8);
                return tiff.getShort(entry + 2) == TYPE_SHORT && value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    /** Sem ela, a foto de um telefone apareceria deitada. Ocupa no máximo o EXIF de onde saiu. */
    private void writeOrientation(int orientation) {
        if (orientation == 1) {
            return;
        }
        ByteBuffer exif = ByteBuffer.wrap(out, written, out.length - written);
        exif.putShort((short) 0xFFE1).putShort((short) 34);
        exif.put("Exif\0\0MM\0*".getBytes(StandardCharsets.ISO_8859_1)).putInt(8);
        exif.putShort((short) 1);
        exif.putShort((short) ORIENTATION_TAG).putShort((short) TYPE_SHORT).putInt(1);
        exif.putShort((short) orientation).putShort((short) 0);
        exif.putInt(0);
        written = exif.position();
    }

    private byte[] png() {
        boolean dataSeen = false;
        copy(8);
        require(matches(in, read + 4, "IHDR"));
        while (true) {
            requireAvailable(12);
            int length = ByteBuffer.wrap(in).getInt(read);
            require(length >= 0 && length <= in.length - read - 12);
            String type = typeAt(read + 4);
            switch (type) {
                case "eXIf", "tEXt", "zTXt", "iTXt", "tIME" -> read += length + 12;
                default -> copy(length + 12);
            }
            dataSeen |= "IDAT".equals(type);
            if ("IEND".equals(type)) {
                require(dataSeen);
                return result();
            }
        }
    }

    private byte[] webp() {
        ByteBuffer source = ByteBuffer.wrap(in).order(ByteOrder.LITTLE_ENDIAN);
        int riffSize = source.getInt(4);
        require(riffSize >= 4 && riffSize <= in.length - 8);
        int end = riffSize + 8;
        boolean dataSeen = false;
        copy(12);
        while (read < end) {
            require(end - read >= 8);
            int length = source.getInt(read + 4);
            require(length >= 0 && length <= end - read - 8);
            int size = 8 + length + (length & 1);
            require(size <= end - read);
            String type = typeAt(read);
            switch (type) {
                case "EXIF", "XMP " -> read += size;
                case "VP8X" -> {
                    require(length >= 10);
                    int flags = written + 8;
                    copy(size);
                    out[flags] &= ~(EXIF_FLAG | XMP_FLAG);
                }
                default -> copy(size);
            }
            dataSeen |= "VP8 ".equals(type) || "VP8L".equals(type) || "ANMF".equals(type);
        }
        require(dataSeen);
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(4, written - 8);
        return result();
    }

    private void copy(int count) {
        System.arraycopy(in, read, out, written, count);
        read += count;
        written += count;
    }

    private byte[] result() {
        return written == out.length ? out : Arrays.copyOf(out, written);
    }

    private String typeAt(int position) {
        return new String(in, position, 4, StandardCharsets.ISO_8859_1);
    }

    private void requireAvailable(int count) {
        require(in.length - read >= count);
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw invalidImage();
        }
    }

    /** Compara com {@code expected}, um byte por caractere. */
    private static boolean matches(byte[] bytes, int position, String expected) {
        if (bytes.length - position < expected.length()) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            if ((bytes[position + i] & 0xFF) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
