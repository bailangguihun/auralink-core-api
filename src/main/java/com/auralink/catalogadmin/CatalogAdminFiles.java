package com.auralink.catalogadmin;

import static com.auralink.catalogadmin.CatalogAdminError.invalid;
import static com.auralink.catalogadmin.CatalogAdminError.storage;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class CatalogAdminFiles {
   static final int MAX_FILES = 5000;
   private static final long MAX_IMAGE_BYTES = 24L * 1024 * 1024;
   private static final long MAX_BOOK_BYTES = 8L * 1024 * 1024;
   private static final long MAX_BOOK_EXPANDED = 64L * 1024 * 1024;
   private static final long MAX_ZIP_EXPANDED = 512L * 1024 * 1024;
   private static final long MAX_IMAGE_PIXELS = 50_000_000;
   private static final int MAX_ZIP_ENTRIES = 5500;

   record FileEntry(String path, String sha256, String extension, long bytes) {
      String contentType() {
         return extension.equals("jpg") ? "image/jpeg" : "image/png";
      }
   }

   record WorkbookUpload(String name, String sha256) {}
   private record Temporary(Path path, String sha256, long bytes) {}

   private final Path root;

   CatalogAdminFiles(@Value("${auralink.catalog-admin.storage-root:}") String configuredRoot) {
      if (configuredRoot.isBlank() || !Path.of(configuredRoot).isAbsolute()) {
         throw new IllegalArgumentException("Catalog admin storage requires an absolute dedicated directory.");
      }
      try {
         this.root = Files.createDirectories(Path.of(configuredRoot)).toRealPath();
      } catch (IOException error) {
         throw new IllegalArgumentException("Catalog admin storage is not accessible.", error);
      }
   }

   WorkbookUpload workbook(UUID task, String filename, InputStream input) {
      String name = logicalPath(filename);
      if (name.contains("/") || !name.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
         throw invalid("请选择不超过 8 MB 的 .xlsx 工作簿。");
      }
      try (input) {
         Temporary temporary = copy(input, MAX_BOOK_BYTES);
         try {
            checkWorkbookArchive(temporary.path());
            try (InputStream workbook = Files.newInputStream(temporary.path())) {
               CatalogAdminWorkbook.read(workbook);
            }
            save(temporary, stage(task, temporary.sha256(), "xlsx"));
            return new WorkbookUpload(name, temporary.sha256());
         } finally {
            Files.deleteIfExists(temporary.path());
         }
      } catch (IOException error) {
         throw storage();
      }
   }

   CatalogAdminWorkbook readWorkbook(UUID task, String hash) {
      try (InputStream input = Files.newInputStream(stage(task, hash, "xlsx"))) {
         return CatalogAdminWorkbook.read(input);
      } catch (IOException error) {
         throw storage();
      }
   }

   List<FileEntry> images(UUID task, String requestedPath, InputStream input) {
      String name = logicalPath(requestedPath);
      try (input) {
         if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            Temporary archive = copy(input, 70L * 1024 * 1024);
            try (InputStream compressed = Files.newInputStream(archive.path())) {
               return zip(task, compressed);
            } finally {
               Files.deleteIfExists(archive.path());
            }
         }
         return List.of(image(task, name, input, MAX_IMAGE_BYTES));
      } catch (IOException error) {
         throw storage();
      }
   }

   private List<FileEntry> zip(UUID task, InputStream input) {
      List<FileEntry> files = new ArrayList<>();
      Set<String> paths = new HashSet<>();
      long remaining = MAX_ZIP_EXPANDED;
      try (var archive = new ZipInputStream(new BufferedInputStream(input))) {
         int count = 0;
         for (var entry = archive.getNextEntry(); entry != null; entry = archive.getNextEntry()) {
            if (++count > MAX_ZIP_ENTRIES) throw invalid("ZIP 内文件数量过多。");
            String entryName = entry.isDirectory() ? entry.getName().replaceFirst("[/\\\\]+$", "") : entry.getName();
            String path = logicalPath(entryName);
            if (entry.isDirectory() || path.startsWith("__MACOSX/") || path.endsWith("/.DS_Store") || path.equals(".DS_Store")) {
               remaining -= transfer(archive, java.io.OutputStream.nullOutputStream(), remaining);
            } else {
               if (!paths.add(path)) throw invalid("ZIP 包含重复路径：" + path);
               FileEntry file = image(task, path, archive, Math.min(remaining, MAX_IMAGE_BYTES));
               files.add(file);
               remaining -= file.bytes();
            }
         }
      } catch (IOException | IllegalArgumentException error) {
         throw invalid("无法读取 ZIP，请检查压缩包和文件名编码。");
      }
      if (files.isEmpty() || files.size() > MAX_FILES) throw invalid("ZIP 内的有效图片数量不符合要求。");
      return List.copyOf(files);
   }

   private FileEntry image(UUID task, String path, InputStream input, long limit) throws IOException {
      Temporary temporary = copy(input, limit);
      try {
         String extension = inspectImage(temporary.path());
         save(temporary, stage(task, temporary.sha256(), extension));
         return new FileEntry(path, temporary.sha256(), extension, temporary.bytes());
      } finally {
         Files.deleteIfExists(temporary.path());
      }
   }

   Path stagedImage(UUID task, FileEntry file) {
      return stage(task, file.sha256(), file.extension());
   }

   String preparePublished(UUID task, UUID batch, UUID asset, FileEntry file) {
      String name = asset + "-" + file.sha256() + "." + file.extension();
      Path destination = root.resolve("batches").resolve(batch.toString()).resolve("r1/images/original").resolve(name);
      try {
         Files.createDirectories(destination.getParent());
         Path source = stagedImage(task, file);
         var hash = digest();
         try (var bytes = new DigestInputStream(Files.newInputStream(source), hash)) {
            if (transfer(bytes, java.io.OutputStream.nullOutputStream(), MAX_IMAGE_BYTES) != file.bytes()
                  || !HexFormat.of().formatHex(hash.digest()).equals(file.sha256())) {
               throw storage();
            }
         }
         // The identical immutable bytes remain available for draft previews and retries.
         if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            try {
               Files.createLink(destination, source);
            } catch (FileAlreadyExistsException ignored) {
               // A concurrent retry may have published the very same file.
            }
         }
         if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
               || !Files.isSameFile(source, destination) || Files.size(destination) != file.bytes()) {
            throw storage();
         }
         forceDirectory(destination.getParent());
         return name;
      } catch (IOException error) {
         throw storage();
      }
   }

   private static String inspectImage(Path path) {
      try (var image = ImageIO.createImageInputStream(path.toFile())) {
         Iterator<ImageReader> readers = ImageIO.getImageReaders(image);
         if (!readers.hasNext()) throw invalid("图片无法解码，仅支持有效的 JPEG 或 PNG。");
         ImageReader reader = readers.next();
         try {
            reader.setInput(image, true, true);
            String format = reader.getFormatName().toLowerCase(Locale.ROOT);
            if (!format.equals("jpeg") && !format.equals("png")) throw invalid("首版支持 JPEG 和 PNG 图片。");
            if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) throw invalid("图片像素数量过大。");
            var decoded = reader.read(0);
            if (decoded == null) throw invalid("图片无法解码。");
            decoded.flush();
            return format.equals("jpeg") ? "jpg" : "png";
         } finally {
            reader.dispose();
         }
      } catch (IOException error) {
         throw invalid("图片损坏或无法解码。");
      }
   }

   private static void checkWorkbookArchive(Path path) throws IOException {
      try (var archive = new ZipInputStream(Files.newInputStream(path))) {
         long remaining = MAX_BOOK_EXPANDED;
         int count = 0;
         for (var entry = archive.getNextEntry(); entry != null; entry = archive.getNextEntry()) {
            if (++count > 1024) throw invalid("Excel 文件内部条目过多。");
            remaining -= transfer(archive, java.io.OutputStream.nullOutputStream(), remaining);
         }
      } catch (java.util.zip.ZipException error) {
         throw invalid("Excel 文件压缩结构无效。");
      }
   }

   private Temporary copy(InputStream input, long limit) throws IOException {
      Path temporary = Files.createTempFile(root, "upload-", ".tmp");
      try {
         var digest = digest();
         long bytes;
         try (var output = new DigestOutputStream(Files.newOutputStream(temporary), digest)) {
            bytes = transfer(input, output, limit);
         }
         if (bytes == 0) throw invalid("文件为空。");
         try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            channel.force(true);
         }
         return new Temporary(temporary, HexFormat.of().formatHex(digest.digest()), bytes);
      } catch (IOException | RuntimeException error) {
         Files.deleteIfExists(temporary);
         throw error;
      }
   }

   private static long transfer(InputStream input, java.io.OutputStream output, long limit) throws IOException {
      byte[] buffer = new byte[64 * 1024];
      long written = 0;
      for (int size; (size = input.read(buffer)) != -1;) {
         written += size;
         if (written > limit) throw invalid("文件或解压大小超过限制。");
         output.write(buffer, 0, size);
      }
      return written;
   }

   private static void save(Temporary source, Path target) throws IOException {
      Files.createDirectories(target.getParent());
      if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
         Files.move(source.path(), target, StandardCopyOption.ATOMIC_MOVE);
      }
      forceDirectory(target.getParent());
      if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != source.bytes()) {
         throw storage();
      }
   }

   private static void forceDirectory(Path path) throws IOException {
      try (var directory = FileChannel.open(path, StandardOpenOption.READ)) {
         directory.force(true);
      }
   }

   private Path stage(UUID task, String sha, String extension) {
      if (!sha.matches("[0-9a-f]{64}") || !List.of("xlsx", "jpg", "png").contains(extension)) throw storage();
      return root.resolve("staging").resolve(task.toString()).resolve(sha + "." + extension);
   }

   private static MessageDigest digest() {
      try {
         return MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException error) {
         throw new IllegalStateException(error);
      }
   }

   static String logicalPath(String value) {
      if (value == null || value.isBlank() || value.length() > 512) throw invalid("无效的文件名。");
      String path = value.replace('\\', '/');
      if (path.codePoints().anyMatch(Character::isISOControl) || path.indexOf(':') >= 0
            || java.util.Arrays.stream(path.split("/", -1)).anyMatch(part -> part.isBlank() || part.equals(".") || part.equals(".."))) {
         throw invalid("图片路径必须是安全的相对路径。");
      }
      return path;
   }
}
