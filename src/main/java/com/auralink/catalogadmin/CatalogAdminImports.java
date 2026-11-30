package com.auralink.catalogadmin;

import static com.auralink.catalogadmin.CatalogAdminError.conflict;
import static com.auralink.catalogadmin.CatalogAdminError.invalid;
import static com.auralink.catalogadmin.CatalogAdminError.missing;

import com.auralink.catalogadmin.CatalogAdminFiles.FileEntry;
import com.auralink.catalogadmin.CatalogAdminWorkbook.Mapping;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class CatalogAdminImports {
   static final int MAX_PUBLISH_ROWS = 500;
   private static final long MAX_DRAFT_BYTES = 8L * 1024 * 1024 * 1024;

   record ImportSummary(UUID id, String label, String source, String rights, String workbookName, long version,
                        String updatedAt, int publishedRows) {}
   record Draft(ImportSummary summary, String workbookHash, Mapping mapping) {
      UUID id() { return summary.id(); }
   }
   record ReviewRow(int row, String title, String author, String number, String imageReference, String imagePath,
                    List<String> candidates, String state, List<String> issues, UUID paintingId) {}
   record Receipt(UUID requestId, UUID batchId, List<Integer> rows, String createdAt) {}
   record Review(ImportSummary summary, Mapping mapping, Mapping suggestion, List<CatalogAdminWorkbook.Field> fields,
                 List<CatalogAdminWorkbook.SheetPreview> sheets, List<String> images, List<ReviewRow> rows,
                 List<Receipt> receipts) {}

   record PublishedRow(int row, UUID paintingId, boolean withdrawn) {}
   record Candidate(int row, String identity, String sourceKey, Map<String, String> values, Map<Integer, String> raw,
                    String reference, FileEntry image, List<String> matches) {}
   record Reviewed(Candidate candidate, ReviewRow row) {}
   record Snapshot(CatalogAdminWorkbook book, List<FileEntry> images, List<Reviewed> rows) {}

   private static final String IMPORT_SELECT = """
       SELECT i.*, (SELECT count(*) FROM catalog_admin_published_rows p WHERE p.import_id = i.id) AS published_rows
         FROM catalog_admin_imports i
       """;

   final CatalogAdminAccounts accounts;
   final CatalogAdminFiles files;
   final NamedParameterJdbcTemplate jdbc;

   CatalogAdminImports(CatalogAdminAccounts accounts, CatalogAdminFiles files) {
      this.accounts = accounts;
      this.files = files;
      this.jdbc = accounts.jdbc;
   }

   List<ImportSummary> list(Authentication actor, int page) {
      accounts.requireAdministrator(actor);
      if (page < 0 || page > 10000) throw invalid("无效的页码。");
      return jdbc.query(IMPORT_SELECT + " ORDER BY updated_at DESC, id DESC LIMIT 25 OFFSET :offset",
         Map.of("offset", page * 25), (row, index) -> summary(row));
   }

   ImportSummary create(Authentication actor, UUID id, String label, String source, String rights) {
      if (id == null) throw invalid("缺少导入任务编号。");
      String displayLabel = required(label, 150, "批次名称");
      String namespace = required(source, 150, "稳定的资料来源名称");
      String rightsNote = required(rights, 500, "图片授权说明");
      return accounts.write(actor, operator -> {
         int inserted = jdbc.update("""
             INSERT INTO catalog_admin_imports(id, label, source_namespace, rights, created_by)
             VALUES (:id, :label, :source, :rights, :actor) ON CONFLICT (id) DO NOTHING
             """, Map.of("id", id, "label", displayLabel, "source", namespace, "rights", rightsNote, "actor", operator.id()));
         var draft = draft(id, true);
         var existing = draft.summary();
         if (!existing.label().equals(displayLabel) || !existing.source().equals(namespace)
               || !existing.rights().equals(rightsNote)) {
            throw conflict("此任务编号已用于另一组资料。");
         }
         if (inserted != 0) {
            accounts.audit(operator, "CREATE_IMPORT", id.toString(), Map.of("label", displayLabel, "source", namespace));
         }
         return existing;
      });
   }

   ImportSummary uploadWorkbook(Authentication actor, UUID id, String filename, InputStream input) {
      accounts.requireAdministrator(actor);
      draft(id, false);
      var uploaded = files.workbook(id, filename, input);
      return accounts.write(actor, operator -> {
         var draft = draft(id, true);
         if (uploaded.sha256().equals(draft.workbookHash())) return draft.summary();
         requireUnpublished(draft);
         jdbc.update("DELETE FROM catalog_admin_import_choices WHERE import_id = :id", Map.of("id", id));
         jdbc.update("""
             UPDATE catalog_admin_imports SET workbook_name = :name, workbook_hash = :hash, mapping = NULL,
                    version = version + 1, updated_at = clock_timestamp() WHERE id = :id
             """, Map.of("id", id, "name", uploaded.name(), "hash", uploaded.sha256()));
         return draft(id, false).summary();
      });
   }

   List<FileEntry> uploadImages(Authentication actor, UUID id, String logicalPath, InputStream input) {
      accounts.requireAdministrator(actor);
      draft(id, false);
      List<FileEntry> entries = files.images(id, logicalPath, input);
      return accounts.write(actor, operator -> {
         draft(id, true);
         Map<String, FileEntry> images = new HashMap<>();
         loadImages(id).forEach(image -> images.put(image.path(), image));
         entries.forEach(image -> images.put(image.path(), image));
         if (images.size() > CatalogAdminFiles.MAX_FILES
               || images.values().stream().mapToLong(FileEntry::bytes).sum() > MAX_DRAFT_BYTES) {
            throw invalid("该任务的图片数量或总大小超过限制。");
         }
         var parameters = entries.stream().map(entry -> Map.<String, Object>of(
            "id", id, "path", entry.path(), "hash", entry.sha256(), "extension", entry.extension(), "bytes", entry.bytes()))
            .toArray(Map[]::new);
         int[] changed = jdbc.batchUpdate("""
             INSERT INTO catalog_admin_import_files(import_id, logical_path, sha256, extension, byte_count)
             VALUES (:id, :path, :hash, :extension, :bytes)
             ON CONFLICT (import_id, logical_path) DO UPDATE SET sha256 = excluded.sha256,
                extension = excluded.extension, byte_count = excluded.byte_count
             WHERE catalog_admin_import_files.sha256 <> excluded.sha256
             """, parameters);
         if (java.util.Arrays.stream(changed).anyMatch(value -> value != 0)) changed(id);
         return entries;
      });
   }

   Review review(Authentication actor, UUID id) {
      accounts.requireAdministrator(actor);
      var draft = draft(id, false);
      var snapshot = snapshot(draft);
      var book = snapshot.book();
      return new Review(draft.summary(), draft.mapping(), book == null ? null : suggestion(draft, book),
         CatalogAdminWorkbook.fields(), book == null ? List.of() : book.previews(),
         snapshot.images().stream().map(FileEntry::path).toList(),
         snapshot.rows().stream().map(Reviewed::row).toList(), receipts(id));
   }

   ImportSummary map(Authentication actor, UUID id, Mapping mapping, boolean remember, long version) {
      accounts.requireAdministrator(actor);
      var before = draft(id, false);
      var book = workbook(before);
      book.rows(mapping);
      String signature = headerSignature(book, mapping);
      return accounts.write(actor, operator -> {
         var current = draft(id, true);
         requireVersion(current, version);
         String encoded = accounts.encode(mapping);
         if (!mapping.equals(current.mapping())) {
            requireUnpublished(current);
            jdbc.update("DELETE FROM catalog_admin_import_choices WHERE import_id = :id", Map.of("id", id));
            jdbc.update("UPDATE catalog_admin_imports SET mapping = CAST(:mapping AS jsonb) WHERE id = :id",
               Map.of("id", id, "mapping", encoded));
            changed(id);
         }
         if (remember) {
            jdbc.update("""
                INSERT INTO catalog_admin_mappings(source_namespace, header_signature, mapping)
                VALUES (:source, :signature, CAST(:mapping AS jsonb))
                ON CONFLICT (source_namespace) DO UPDATE
                    SET header_signature = excluded.header_signature, mapping = excluded.mapping
                """, Map.of("source", namespace(current.summary().source()), "signature", signature, "mapping", encoded));
         }
         return draft(id, false).summary();
      });
   }

   ImportSummary choose(Authentication actor, UUID id, int number, String path, long version) {
      accounts.requireAdministrator(actor);
      var before = draft(id, false);
      requireVersion(before, version);
      var book = workbook(before);
      if (book.rows(before.mapping()).stream().noneMatch(row -> row.number() == number)) throw missing("该工作表行不存在。");
      return accounts.write(actor, operator -> {
         requireVersion(draft(id, true), version);
         if (published(id).containsKey(number)) throw conflict("已发布作品的图片已经固定。");
         var key = Map.of("id", id, "number", number);
         int affected;
         if (path == null) {
            affected = jdbc.update("DELETE FROM catalog_admin_import_choices WHERE import_id = :id AND row_number = :number", key);
         } else {
            var file = image(id, path);
            affected = jdbc.update("""
                INSERT INTO catalog_admin_import_choices(import_id, row_number, logical_path)
                VALUES (:id, :number, :path)
                ON CONFLICT (import_id, row_number) DO UPDATE SET logical_path = excluded.logical_path
                WHERE catalog_admin_import_choices.logical_path <> excluded.logical_path
                """, Map.of("id", id, "number", number, "path", file.path()));
         }
         if (affected > 0) changed(id);
         return draft(id, false).summary();
      });
   }

   FileEntry previewFile(Authentication actor, UUID id, String path) {
      accounts.requireAdministrator(actor);
      return image(id, path);
   }

   Snapshot snapshot(Draft draft) {
      List<FileEntry> images = loadImages(draft.id());
      if (draft.workbookHash() == null) return new Snapshot(null, images, List.of());
      var book = workbook(draft);
      if (draft.mapping() == null) return new Snapshot(book, images, List.of());
      var mapping = draft.mapping();
      var columns = mapping.columns();
      Map<String, FileEntry> byPath = new HashMap<>();
      images.forEach(image -> byPath.put(image.path(), image));
      var choices = choices(draft.id());
      var index = new CatalogAdminWorkbook.ImageIndex(images.stream().map(FileEntry::path).toList());
      List<Candidate> candidates = new ArrayList<>();
      for (var row : book.rows(mapping)) {
         Map<String, String> values = new LinkedHashMap<>();
         columns.forEach((field, position) -> values.put(field, row.get(position).strip()));
         String number = values.getOrDefault("number", "");
         String reference = values.getOrDefault("image", "");
         if (reference.isBlank()) reference = number;
         var manual = choices.get(row.number());
         var matches = manual == null ? index.match(reference) : List.of(manual);
         var image = matches.size() == 1 ? byPath.get(matches.get(0)) : null;
         String identity = !number.isBlank() ? "id:" + CatalogAdminWorkbook.fileKey(number)
            : (image == null ? null : "file:" + CatalogAdminWorkbook.fileKey(image.path()));
         String key = identity == null ? null : "admin:" + sha(namespace(draft.summary().source())) + ":" + sha(identity);
         candidates.add(new Candidate(row.number(), identity, key, values, row.cells(), reference, image, matches));
      }
      var previous = published(draft.id());
      Set<String> usedKeys = storedIdentities(candidates);
      Set<String> knownImages = storedImages(images);
      Set<String> knownTitles = storedTitles(candidates);
      Map<String, Integer> rowKeys = new HashMap<>();
      Map<String, Integer> rowImages = new HashMap<>();
      Map<String, Integer> rowTitles = new HashMap<>();
      for (var candidate : candidates) {
         if (candidate.sourceKey() != null) rowKeys.merge(candidate.sourceKey(), 1, Integer::sum);
         if (candidate.image() != null) rowImages.merge(candidate.image().sha256(), 1, Integer::sum);
         rowTitles.merge(candidate.values().get("title"), 1, Integer::sum);
      }
      List<Reviewed> reviewed = candidates.stream().map(candidate -> {
         var stored = previous.get(candidate.row());
         boolean duplicate = candidate.sourceKey() != null &&
            (rowKeys.get(candidate.sourceKey()) > 1 || usedKeys.contains(candidate.sourceKey()));
         boolean repeatedImage = candidate.image() != null &&
            (rowImages.get(candidate.image().sha256()) > 1 || knownImages.contains(candidate.image().sha256()));
         String title = candidate.values().get("title");
         boolean sameTitle = rowTitles.get(title) > 1 || knownTitles.contains(title);
         return new Reviewed(candidate, classify(candidate, stored, duplicate, repeatedImage, sameTitle));
      }).toList();
      return new Snapshot(book, images, reviewed);
   }

   private static ReviewRow classify(Candidate candidate, PublishedRow existing, boolean duplicate, boolean repeatedImage, boolean sameTitle) {
      List<String> issues = new ArrayList<>();
      var title = candidate.values().getOrDefault("title", "");
      var image = candidate.image();
      boolean valid = true;
      if (existing == null) {
         if (title.isBlank()) issues.add("缺少画名");
         if (title.length() > 500) issues.add("画名超过 500 字");
         if (image == null) issues.add(candidate.matches().size() > 1 ? "有多个图片候选" : "缺少匹配图片");
         if (duplicate) issues.add("同来源编号或图片路径已被使用");
         if (candidate.identity() != null && candidate.identity().length() > 600) issues.add("来源编号过长");
         valid = issues.isEmpty();
         if (repeatedImage) issues.add("图片内容与其他记录相同，请核对");
         if (!title.isBlank() && sameTitle) issues.add("有同名作品，请核对来源和图片");
      }
      String state = existing == null ? (valid ? "READY" : "NEEDS_REVIEW")
         : (existing.withdrawn() ? "WITHDRAWN" : "PUBLISHED");
      return new ReviewRow(candidate.row(), title, candidate.values().getOrDefault("author", ""),
         candidate.values().getOrDefault("number", ""), candidate.reference(), image == null ? null : image.path(),
         candidate.matches().stream().limit(20).toList(), state, List.copyOf(issues), existing == null ? null : existing.paintingId());
   }

   Draft draft(UUID id, boolean lock) {
      return jdbc.query(IMPORT_SELECT + " WHERE i.id = :id" + (lock ? " FOR UPDATE OF i" : ""), Map.of("id", id),
         (row, index) -> {
            String mapping = row.getString("mapping");
            return new Draft(summary(row), row.getString("workbook_hash"),
               mapping == null ? null : accounts.decode(mapping, Mapping.class));
         }).stream().findFirst().orElseThrow(() -> missing("导入任务不存在。"));
   }

   private static ImportSummary summary(ResultSet row) throws SQLException {
      return new ImportSummary(row.getObject("id", UUID.class), row.getString("label"), row.getString("source_namespace"),
         row.getString("rights"), row.getString("workbook_name"), row.getLong("version"),
         row.getObject("updated_at", OffsetDateTime.class).toInstant().toString(), row.getInt("published_rows"));
   }

   private CatalogAdminWorkbook workbook(Draft draft) {
      if (draft.workbookHash() == null) throw conflict("请先上传 Excel 工作簿。");
      return files.readWorkbook(draft.id(), draft.workbookHash());
   }

   private Mapping suggestion(Draft draft, CatalogAdminWorkbook book) {
      List<Mapping> saved = jdbc.query("""
          SELECT header_signature, mapping FROM catalog_admin_mappings WHERE source_namespace = :source
          """, Map.of("source", namespace(draft.summary().source())), (row, index) -> {
            var stored = accounts.decode(row.getString("mapping"), Mapping.class);
            try {
               return headerSignature(book, stored).equals(row.getString("header_signature")) ? stored : null;
            } catch (com.auralink.api.v1.error.ApiV1Exception incompatible) {
               return null;
            }
         });
      return saved.stream().filter(java.util.Objects::nonNull).findFirst().orElseGet(book::suggest);
   }

   private String headerSignature(CatalogAdminWorkbook book, Mapping mapping) {
      if (mapping == null || mapping.sheet() == null || book.previews().stream().noneMatch(sheet -> mapping.sheet().equals(sheet.name()))) {
         throw invalid("所选工作表不存在。");
      }
      return sha(accounts.encode(book.header(mapping).cells()));
   }

   private List<FileEntry> loadImages(UUID id) {
      return jdbc.query("""
          SELECT logical_path, sha256, extension, byte_count FROM catalog_admin_import_files
           WHERE import_id = :id ORDER BY logical_path
          """, Map.of("id", id), CatalogAdminImports::fileEntry);
   }

   private FileEntry image(UUID id, String path) {
      return jdbc.query("""
          SELECT logical_path, sha256, extension, byte_count FROM catalog_admin_import_files
           WHERE import_id = :id AND logical_path = :path
          """, Map.of("id", id, "path", CatalogAdminFiles.logicalPath(path)), CatalogAdminImports::fileEntry)
         .stream().findFirst().orElseThrow(() -> missing("该图片尚未上传。"));
   }

   private static FileEntry fileEntry(ResultSet row, int index) throws SQLException {
      return new FileEntry(row.getString("logical_path"), row.getString("sha256"),
         row.getString("extension"), row.getLong("byte_count"));
   }

   private Map<Integer, String> choices(UUID id) {
      Map<Integer, String> result = new HashMap<>();
      jdbc.query("SELECT row_number, logical_path FROM catalog_admin_import_choices WHERE import_id = :id",
         Map.of("id", id), row -> { result.put(row.getInt(1), row.getString(2)); });
      return result;
   }

   Map<Integer, PublishedRow> published(UUID id) {
      Map<Integer, PublishedRow> result = new HashMap<>();
      jdbc.query("SELECT row_number, painting_id, withdrawn_at FROM catalog_admin_published_rows WHERE import_id = :id",
         Map.of("id", id), row -> {
            int number = row.getInt(1);
            result.put(number, new PublishedRow(number, row.getObject(2, UUID.class), row.getObject(3) != null));
         });
      return result;
   }

   private Set<String> storedIdentities(List<Candidate> rows) {
      var keys = rows.stream().map(Candidate::sourceKey).filter(java.util.Objects::nonNull).distinct().toList();
      if (keys.isEmpty()) return Set.of();
      return new HashSet<>(jdbc.queryForList(
         "SELECT source_key FROM catalog_admin_published_rows WHERE source_key IN (:keys)", Map.of("keys", keys), String.class));
   }

   private Set<String> storedImages(List<FileEntry> images) {
      var hashes = images.stream().map(FileEntry::sha256).distinct().toList();
      if (hashes.isEmpty()) return Set.of();
      return new HashSet<>(jdbc.queryForList(
         "SELECT DISTINCT content_sha256 FROM catalog_media_assets WHERE content_sha256 IN (:hashes)",
         Map.of("hashes", hashes), String.class));
   }

   private Set<String> storedTitles(List<Candidate> rows) {
      var titles = rows.stream().map(row -> row.values().get("title"))
         .filter(title -> !title.isBlank() && title.length() <= 500).distinct().toList();
      if (titles.isEmpty()) return Set.of();
      return new HashSet<>(jdbc.queryForList("SELECT DISTINCT title FROM catalog_paintings WHERE title IN (:titles)",
         Map.of("titles", titles), String.class));
   }

   List<Receipt> receipts(UUID id) {
      return jdbc.query("""
          SELECT request_id, batch_id, row_numbers::text, created_at FROM catalog_admin_publications
           WHERE import_id = :id ORDER BY created_at DESC, request_id
          """, Map.of("id", id), this::receipt);
   }

   Receipt receipt(UUID id, UUID request) {
      return jdbc.query("""
          SELECT request_id, batch_id, row_numbers::text, created_at FROM catalog_admin_publications
           WHERE import_id = :id AND request_id = :request
          """, Map.of("id", id, "request", request), this::receipt).stream().findFirst().orElse(null);
   }

   private Receipt receipt(ResultSet row, int index) throws SQLException {
      return new Receipt(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
         List.of(accounts.decode(row.getString(3), Integer[].class)), row.getObject(4, OffsetDateTime.class).toInstant().toString());
   }

   void changed(UUID id) {
      jdbc.update("UPDATE catalog_admin_imports SET version = version + 1, updated_at = clock_timestamp() WHERE id = :id",
         Map.of("id", id));
   }

   static void requireVersion(Draft draft, long version) {
      if (draft.summary().version() != version) throw conflict("导入任务已发生变化，请刷新核对后再提交。");
   }

   private static void requireUnpublished(Draft draft) {
      if (draft.summary().publishedRows() > 0) throw conflict("已部分发布的任务可以补图，工作簿和映射已经固定。");
   }

   static String sha(String value) {
      try {
         return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
      } catch (NoSuchAlgorithmException error) {
         throw new IllegalStateException(error);
      }
   }

   private static String namespace(String source) {
      return java.text.Normalizer.normalize(source, java.text.Normalizer.Form.NFKC)
         .strip().toLowerCase(Locale.ROOT).replaceAll("[\\p{Z}\\s]+", " ");
   }

   private static String required(String value, int limit, String label) {
      if (value == null || value.isBlank() || value.strip().length() > limit) {
         throw invalid("请填写" + label + "（最多 " + limit + " 字）。");
      }
      return value.strip();
   }
}
