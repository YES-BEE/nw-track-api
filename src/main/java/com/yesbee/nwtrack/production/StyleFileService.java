package com.yesbee.nwtrack.production;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class StyleFileService {
    private static final long MAX_FILE_SIZE = 5L * 1024 * 1024;
    private final JdbcTemplate jdbc;
    private final Path directory;

    public StyleFileService(JdbcTemplate jdbc,
                            @Value("${nwtrack.style-files-directory:./style-files}") String directory) {
        this.jdbc = jdbc;
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    public Map<String, Object> upload(UUID styleId, MultipartFile file, UUID actor) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("A non-empty file is required");
        if (file.getSize() > MAX_FILE_SIZE) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "File size must not exceed 5 MB");

        String originalFilename = safeFilename(file.getOriginalFilename());
        String extension = extension(originalFilename);
        String contentType = contentType(extension);
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read uploaded style file", e);
        }
        if (!matchesSignature(extension, content)) {
            throw new IllegalArgumentException("File contents do not match the supported file type");
        }

        String storageKey = UUID.randomUUID() + "." + extension;
        Path target = directory.resolve(storageKey).normalize();
        if (!target.startsWith(directory)) throw new IllegalStateException("Invalid style file storage key");
        try {
            Files.createDirectories(directory);
            Files.write(target, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to store uploaded style file", e);
        }

        UUID fileId = UUID.randomUUID();
        try {
            jdbc.update("""
                insert into style_files(id,style_id,storage_key,original_filename,content_type,file_size,uploaded_by)
                values (?,?,?,?,?,?,?)
                """, fileId, styleId, storageKey, originalFilename, contentType, content.length, actor);
        } catch (RuntimeException e) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException cleanupError) {
                e.addSuppressed(cleanupError);
            }
            throw e;
        }
        return metadata(styleId, fileId);
    }

    public List<Map<String, Object>> list(UUID styleId) {
        return jdbc.queryForList("""
            select id,style_id,original_filename,content_type,file_size,uploaded_by,uploaded_at
            from style_files where style_id=? order by uploaded_at,id
            """, styleId);
    }

    public Download download(UUID styleId, UUID fileId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
            select storage_key,original_filename,content_type,file_size
            from style_files where style_id=? and id=?
            """, styleId, fileId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Style file not found");
        Map<String, Object> row = rows.getFirst();
        String storageKey = (String) row.get("storage_key");
        Path file = directory.resolve(storageKey).normalize();
        if (!file.startsWith(directory)) throw new IllegalStateException("Invalid style file storage key");
        if (!Files.isRegularFile(file)) throw new IllegalStateException("Stored style file is missing: " + fileId);
        return new Download(new FileSystemResource(file), (String) row.get("original_filename"),
                (String) row.get("content_type"), ((Number) row.get("file_size")).longValue());
    }

    private Map<String, Object> metadata(UUID styleId, UUID fileId) {
        return jdbc.queryForMap("""
            select id,style_id,original_filename,content_type,file_size,uploaded_by,uploaded_at
            from style_files where style_id=? and id=?
            """, styleId, fileId);
    }

    private static String safeFilename(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new IllegalArgumentException("File name is required");
        }
        String normalized = originalFilename.replace('\\', '/');
        String filename = normalized.substring(normalized.lastIndexOf('/') + 1).strip();
        if (filename.isEmpty() || filename.length() > 255
                || filename.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("File name must be at most 255 characters");
        }
        return filename;
    }

    private static String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 1 || dot == filename.length() - 1) throw new IllegalArgumentException("Unsupported file type");
        String extension = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!Set.of("pdf", "doc", "docx", "jpg", "jpeg", "png", "gif", "webp", "bmp").contains(extension)) {
            throw new IllegalArgumentException("Supported files are PDF, DOC/DOCX, and JPG/JPEG/PNG/GIF/WEBP/BMP images");
        }
        return extension;
    }

    private static String contentType(String extension) {
        return switch (extension) {
            case "pdf" -> "application/pdf";
            case "doc" -> "application/msword";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            default -> throw new IllegalArgumentException("Unsupported file type");
        };
    }

    private static boolean matchesSignature(String extension, byte[] bytes) {
        return switch (extension) {
            case "pdf" -> begins(bytes, new byte[]{'%', 'P', 'D', 'F', '-'});
            case "doc" -> begins(bytes, new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                    (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1});
            case "docx" -> begins(bytes, new byte[]{'P', 'K', 0x03, 0x04});
            case "jpg", "jpeg" -> begins(bytes, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
            case "png" -> begins(bytes, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
            case "gif" -> begins(bytes, new byte[]{'G', 'I', 'F', '8'});
            case "webp" -> bytes.length >= 12 && Arrays.equals(Arrays.copyOfRange(bytes, 0, 4), new byte[]{'R', 'I', 'F', 'F'})
                    && Arrays.equals(Arrays.copyOfRange(bytes, 8, 12), new byte[]{'W', 'E', 'B', 'P'});
            case "bmp" -> begins(bytes, new byte[]{'B', 'M'});
            default -> false;
        };
    }

    private static boolean begins(byte[] bytes, byte[] signature) {
        return bytes.length >= signature.length && Arrays.equals(Arrays.copyOf(bytes, signature.length), signature);
    }

    public record Download(Resource resource, String filename, String contentType, long size) {}
}
