package ru.clearbarn.logbuilder.journal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.model.entry.CellAttachment;
import ru.clearbarn.logbuilder.model.entry.CellId;

import static ru.clearbarn.logbuilder.journal.EntryRequest.invalid;

record EntryImage(String name, String mediaType, byte[] bytes, String sha256) {
    private static final long MAX_BYTES = 1_048_576;
    private static final long MAX_PIXELS = 16_000_000;
    private static final Set<String> TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif", "image/avif");

    static EntryImage read(MultipartFile file) {
        if (file.isEmpty()) throw invalid("Передан пустой файл.");
        if (file.getSize() > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Размер изображения превышает 1 МБ.");
        }
        var name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 255 || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid("Недопустимое имя файла.");
        }
        var type = file.getContentType();
        if (type == null || !TYPES.contains(type)) throw invalid("Неподдерживаемый тип изображения.");
        try {
            var bytes = file.getBytes();
            if (!readable(bytes, type)) throw invalid("Содержимое файла не соответствует формату изображения.");
            return new EntryImage(name, type, bytes, EntryRequest.sha256(bytes));
        } catch (IOException ex) {
            throw invalid("Не удалось прочитать изображение.");
        }
    }

    private static boolean readable(byte[] bytes, String type) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                if (!type.equals("image/" + reader.getFormatName().toLowerCase(Locale.ROOT))) return false;
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > MAX_PIXELS) return false;
                reader.addIIOReadWarningListener((source, message) -> {
                    throw new IllegalArgumentException(message);
                });
                return reader.read(0) != null;
            } finally {
                reader.dispose();
            }
        } catch (RuntimeException malformed) {
            // Some readers report invalid stream data through unchecked exceptions.
            return false;
        }
    }

    CellAttachment attachment(CellId key) {
        var attachment = new CellAttachment();
        attachment.setKey(key);
        attachment.setStorageKey(UUID.randomUUID().toString());
        attachment.setOriginalName(name);
        attachment.setMediaType(mediaType);
        attachment.setSizeBytes((long) bytes.length);
        attachment.setSha256(sha256);
        attachment.setContent(bytes);
        return attachment;
    }
}
