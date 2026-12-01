package com.offerpilot.application.service;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 管理 Boss 简历文件（图片或 PDF）。
 *
 * <p>Boss 聊天窗口有两个上传入口：{@code div.btn-sendimg}（只能发图片）和
 * {@code div.upload-resume-dialog} 弹层里的「上传附件简历」（支持 PDF/DOC/DOCX/JPG/PNG，20M 内）。
 * 这里统一存一份简历文件，由 worker 按扩展名选择用哪个入口发送。
 * 文件保存在程序启动目录之外，不写入 classpath 或 JAR。
 */
@Service
public class BossResumeImageService {

    public static final long MAX_FILE_SIZE = 20L * 1024 * 1024;
    public static final String PREVIEW_URL = "/api/boss/config/resume-image/content";

    private static final List<String> SUPPORTED_EXTENSIONS = List.of("pdf", "png", "jpg", "gif");
    private final Path storageDirectory = Paths.get(System.getProperty("user.dir"), "data", "boss", "resume")
            .toAbsolutePath()
            .normalize();

    public synchronized ResumeImageInfo save(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的简历文件");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("简历文件大小不能超过 20MB");
        }

        Files.createDirectories(storageDirectory);
        Path temporaryFile = Files.createTempFile(storageDirectory, "resume-upload-", ".tmp");
        try {
            file.transferTo(temporaryFile);
            if (Files.size(temporaryFile) > MAX_FILE_SIZE) {
                throw new IllegalArgumentException("简历文件大小不能超过 20MB");
            }

            String extension = detectExtension(temporaryFile);
            Path target = storageDirectory.resolve("resume." + extension);
            moveReplacing(temporaryFile, target);
            deleteOtherResumeFiles(target);
            return toInfo(target);
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    public synchronized Optional<ResumeImageInfo> getCurrentImage() {
        return findCurrentImagePath().map(path -> {
            try {
                return toInfo(path);
            } catch (IOException e) {
                return null;
            }
        });
    }

    public synchronized Optional<Path> getCurrentImagePath() {
        return findCurrentImagePath();
    }

    public Map<String, Object> getMetadata() {
        return getCurrentImage()
                .map(info -> Map.<String, Object>of(
                        "exists", true,
                        "fileName", info.fileName(),
                        "contentType", info.contentType(),
                        "size", info.size(),
                        "updatedAt", info.updatedAt(),
                        "previewUrl", PREVIEW_URL
                ))
                .orElseGet(() -> Map.of("exists", false));
    }

    private Optional<Path> findCurrentImagePath() {
        for (String extension : SUPPORTED_EXTENSIONS) {
            Path candidate = storageDirectory.resolve("resume." + extension);
            if (Files.isRegularFile(candidate) && Files.isReadable(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * 判断上传的是什么文件：PDF 看文件头 {@code %PDF}，其余交给 ImageIO 校验真实图片。
     * 不能只信扩展名或 Content-Type，否则改个后缀就能塞任意文件进来。
     */
    private String detectExtension(Path file) throws IOException {
        byte[] head = new byte[5];
        try (java.io.InputStream in = Files.newInputStream(file)) {
            int read = in.read(head);
            if (read >= 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F') {
                return "pdf";
            }
        }
        return detectImageExtension(file);
    }

    private String detectImageExtension(Path image) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(image.toFile())) {
            if (input == null) {
                throw new IllegalArgumentException("无法读取图片文件");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("文件不是有效的 PNG、JPG 或 GIF 图片");
            }

            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                // 读取尺寸会让 ImageIO 实际解析图片头，避免只相信文件名或 Content-Type。
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0) {
                    throw new IllegalArgumentException("图片尺寸无效");
                }
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                return switch (format) {
                    case "png" -> "png";
                    case "jpeg", "jpg" -> "jpg";
                    case "gif" -> "gif";
                    default -> throw new IllegalArgumentException("仅支持 PNG、JPG、JPEG 和 GIF 图片");
                };
            } finally {
                reader.dispose();
            }
        }
    }

    private void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteOtherResumeFiles(Path retained) throws IOException {
        for (String extension : SUPPORTED_EXTENSIONS) {
            Path candidate = storageDirectory.resolve("resume." + extension);
            if (!candidate.equals(retained)) {
                Files.deleteIfExists(candidate);
            }
        }
    }

    private ResumeImageInfo toInfo(Path path) throws IOException {
        String fileName = path.getFileName().toString();
        String extension = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String contentType = switch (extension) {
            case "pdf" -> "application/pdf";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            default -> "image/jpeg";
        };
        return new ResumeImageInfo(
                path,
                fileName,
                contentType,
                Files.size(path),
                Files.getLastModifiedTime(path).toMillis()
        );
    }

    public record ResumeImageInfo(Path path, String fileName, String contentType, long size, long updatedAt) {
    }
}
