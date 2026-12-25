package br.com.lumilivre.api.service.infra.storage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Copia de um arquivo de imagem só os blocos que decodificam a imagem ou mudam
 * como ela aparece; qualquer outro, conhecido ou não, fica de fora. Os dados da
 * imagem vão como vieram, sem codificar de novo, então não há perda de qualidade.
 *
 * <p>JPEG, PNG, WEBP e GIF são reconhecidos pelos primeiros bytes; outro tipo
 * segue intacto. Uma estrutura que não dá para seguir até o fim da imagem é recusada.
 */
final class PictureOnly {

    private static final int ICC_FLAG = 0x20;
    private static final int ALPHA_FLAG = 0x10;
    private static final int ANIMATION_FLAG = 0x02;
    /** Não é uma flag do formato: fica fora do byte delas. */
    private static final int IMAGE_SEEN = 0x100;
    private static final int ORIENTATION_TAG = 0x0112;
    private static final int TYPE_SHORT = 3;
    /** O segmento EXIF que leva só a orientação, com o marcador. */
    private static final int ORIENTATION_SEGMENT = 36;

    private final byte[] in;
    /**
     * Do tamanho da entrada: o que se grava ocupa no máximo o que saiu. A exceção é
     * o EXIF da orientação, que aumenta este espaço quando não cabe no lugar do original.
     */
    private byte[] out;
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
        if (matches(bytes, 0, "GIF87a") || matches(bytes, 0, "GIF89a")) {
            return new PictureOnly(bytes).gif();
        }
        return bytes;
    }

    private byte[] jpeg() {
        boolean frameSeen = false;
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
                writeOrientation(orientation(read + 10, size - 10), size);
                read += size;
            } else if (marker == 0xE0 && matches(in, read + 4, "JFIF\0")) {
                // Os dois últimos campos são o tamanho da miniatura, que fica de fora.
                copyFields(size, 12, 14);
            } else if (marker == 0xEE && matches(in, read + 4, "Adobe")) {
                copyFields(size, 12, 12);
            } else if (decodes(marker) || marker == 0xE2 && matches(in, read + 4, "ICC_PROFILE\0")) {
                copy(size);
            } else {
                read += size;
            }
            frameSeen |= isFrame(marker);
            if (marker == 0xDA) {
                require(frameSeen);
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

    /** Quadro, tabelas (DHT, DAC, DQT), início e altura da leitura, intervalo e hierarquia. */
    private static boolean decodes(int marker) {
        return isFrame(marker) || marker == 0xC4 || marker == 0xCC || marker >= 0xDA && marker <= 0xDF;
    }

    /** SOF0 a SOF15; no meio deles ficam as tabelas C4 e CC e o C8, reservado. */
    private static boolean isFrame(int marker) {
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    /**
     * Grava o segmento com {@code total} bytes: os primeiros {@code copied} como
     * vieram e o resto em zero. Um segmento mais curto que isso é inválido e sai.
     */
    private void copyFields(int size, int copied, int total) {
        int next = read + size;
        if (size >= total + 4) {
            ByteBuffer.wrap(in, read, 2).get(out, written, 2);
            ByteBuffer.wrap(out).putShort(written + 2, (short) (total + 2));
            System.arraycopy(in, read + 4, out, written + 4, copied);
            written += total + 4;
        }
        read = next;
    }

    /**
     * Dados comprimidos: vão até um marcador que não seja FF00 (byte 0xFF) nem RST0 a RST7.
     * Antes de um marcador pode haver 0xFF repetido.
     */
    private void copyScan() {
        int end = read;
        while (true) {
            require(end < in.length - 1);
            if (in[end] != (byte) 0xFF) {
                end++;
                continue;
            }
            int next = in[end + 1] & 0xFF;
            if (next == 0xFF) {
                end++;
                continue;
            }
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
        // Cada entrada tem 12 bytes. O endereço de 4 que vem depois da última pode faltar.
        int readable = Math.min(entries, (size - directory - 2) / 12);
        for (int i = 0; i < readable; i++) {
            int entry = directory + 2 + i * 12;
            if (tiff.getShort(entry) == ORIENTATION_TAG) {
                int value = tiff.getShort(entry + 8);
                return tiff.getShort(entry + 2) == TYPE_SHORT && value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    /**
     * Sem ela, a foto de um telefone apareceria deitada. O EXIF gravado é sempre completo,
     * então passa do original, de {@code replaced} bytes, quando este não tem o endereço final.
     */
    private void writeOrientation(int orientation, int replaced) {
        if (orientation == 1) {
            return;
        }
        if (replaced < ORIENTATION_SEGMENT) {
            out = Arrays.copyOf(out, out.length + ORIENTATION_SEGMENT - replaced);
        }
        ByteBuffer exif = ByteBuffer.wrap(out, written, out.length - written);
        exif.putShort((short) 0xFFE1).putShort((short) (ORIENTATION_SEGMENT - 2));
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
            // O IHDR tem 13 bytes e só existe no começo.
            require(!"IHDR".equals(type) || length == 13 && read == 8);
            switch (type) {
                case "IHDR", "PLTE", "IDAT", "IEND",
                        "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "sBIT", "bKGD", "pHYs",
                        "acTL", "fcTL", "fdAT" -> copy(length + 12);
                default -> {
                    // A inicial maiúscula marca um bloco sem o qual a imagem não abre.
                    require(Character.isLowerCase(type.charAt(0)));
                    read += length + 12;
                }
            }
            dataSeen |= "IDAT".equals(type) && length > 0;
            if ("IEND".equals(type)) {
                require(dataSeen);
                return result();
            }
        }
    }

    private byte[] webp() {
        int riffSize = littleEndian(in).getInt(4);
        require(riffSize >= 4 && riffSize <= in.length - 8);
        copy(12);
        int present = webpChunks(riffSize + 8, false);
        require((present & IMAGE_SEEN) != 0);
        if (matches(out, 12, "VP8X")) {
            out[20] &= (byte) present;
        }
        littleEndian(out).putInt(4, written - 8);
        return result();
    }

    /**
     * Copia os blocos até {@code end}: os do arquivo ou os de um quadro da animação.
     * Devolve as flags do VP8X que correspondem ao que foi copiado, e IMAGE_SEEN.
     */
    private int webpChunks(int end, boolean inFrame) {
        int present = 0;
        while (read < end) {
            require(end - read >= 8);
            int length = littleEndian(in).getInt(read + 4);
            require(length >= 0 && length <= end - read - 8);
            int size = 8 + length + (length & 1);
            require(size <= end - read);
            String type = typeAt(read);
            if (type.equals("VP8 ") || type.equals("VP8L") || type.equals("ALPH")) {
                // O cabeçalho do quadro tem 10 bytes no VP8 e 5 no VP8L.
                require(!type.equals("VP8 ") || length >= 10);
                require(!type.equals("VP8L") || length >= 5);
                present |= type.equals("ALPH") ? ALPHA_FLAG : IMAGE_SEEN;
                // O VP8L pode ter transparência nos dados, e o bit que a anuncia é só uma dica.
                if (type.equals("VP8L")) {
                    present |= ALPHA_FLAG;
                }
                copy(size);
            } else if (type.equals("ANMF") && !inFrame) {
                require(length >= 16);
                int frame = written;
                int next = read + size;
                copy(24);
                int shown = webpChunks(next, true);
                require((shown & IMAGE_SEEN) != 0);
                present |= shown;
                littleEndian(out).putInt(frame + 4, written - frame - 8);
            } else if (type.equals("VP8X") && !inFrame) {
                require(length == 10 && read == 12);
                copy(size);
            } else if ((type.equals("ICCP") || type.equals("ANIM")) && !inFrame) {
                present |= type.equals("ICCP") ? ICC_FLAG : ANIMATION_FLAG;
                copy(size);
            } else {
                read += size;
            }
        }
        return present;
    }

    private byte[] gif() {
        boolean imageSeen = false;
        // Onde está, na saída, o controle que espera o próximo desenho; -1 quando não há.
        int control = -1;
        requireAvailable(13);
        copyWithColours(13, in[10]);
        while (true) {
            requireAvailable(1);
            switch (in[read]) {
                case 0x3B -> {
                    require(imageSeen);
                    copy(1);
                    return result();
                }
                case 0x2C -> {
                    requireAvailable(10);
                    copyWithColours(10, in[read + 9]);
                    requireAvailable(1);
                    int start = read++;
                    skipSubBlocks();
                    int end = read;
                    read = start;
                    copy(end - start);
                    imageSeen = true;
                    control = -1;
                }
                case 0x21 -> control = gifExtension(control);
                default -> require(false);
            }
        }
    }

    /**
     * Fica o tempo e a transparência do quadro (F9) e o número de repetições (FF); outra extensão sai.
     * Devolve onde está o controle que ainda espera um desenho.
     */
    private int gifExtension(int control) {
        int pending = control;
        int start = read;
        read += 2;
        skipSubBlocks();
        int next = read;
        read = start;
        if (matches(in, start, "!\u00F9\4")) {
            pending = written;
            copy(7);
            out[written++] = 0;
        } else if (matches(in, start, "!\u00FF\u000BNETSCAPE2.0\3\1")
                || matches(in, start, "!\u00FF\u000BANIMEXTS1.0\3\1")) {
            copy(18);
            out[written++] = 0;
        } else if (pending >= 0 && matches(in, start, "!\1")) {
            // O texto simples também é um desenho: o controle de 8 bytes era dele e sai junto.
            System.arraycopy(out, pending + 8, out, pending, written - pending - 8);
            written -= 8;
            pending = -1;
        }
        read = next;
        return pending;
    }

    /** Cada sub-bloco começa pelo seu tamanho, e um de tamanho zero encerra a sequência. */
    private void skipSubBlocks() {
        int length;
        do {
            requireAvailable(1);
            length = in[read] & 0xFF;
            requireAvailable(length + 1);
            read += length + 1;
        } while (length != 0);
    }

    /** Um cabeçalho e a tabela de cores que as flags dele anunciam. */
    private void copyWithColours(int header, byte flags) {
        int size = header + ((flags & 0x80) == 0 ? 0 : 3 << (flags & 7) + 1);
        requireAvailable(size);
        copy(size);
    }

    private void copy(int count) {
        System.arraycopy(in, read, out, written, count);
        read += count;
        written += count;
    }

    private byte[] result() {
        return written == out.length ? out : Arrays.copyOf(out, written);
    }

    private static ByteBuffer littleEndian(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private String typeAt(int position) {
        return new String(in, position, 4, StandardCharsets.ISO_8859_1);
    }

    private void requireAvailable(int count) {
        require(in.length - read >= count);
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new StorageException("The image is damaged or incomplete.");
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
