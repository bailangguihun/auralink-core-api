package com.auralink.catalogadmin;

import static com.auralink.catalogadmin.CatalogAdminError.conflict;
import static com.auralink.catalogadmin.CatalogAdminError.invalid;
import static com.auralink.catalogadmin.CatalogAdminError.missing;

import com.auralink.catalogadmin.CatalogAdminImports.Candidate;
import com.auralink.catalogadmin.CatalogAdminImports.Draft;
import com.auralink.catalogadmin.CatalogAdminImports.Receipt;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class CatalogAdminPublication {
   private static final String ANNOTATION = "admin-workbook";
   private static final Map<String, String> FIELD_KEYS = Map.of(
      "dynasty", "legacy.creation_dynasty_raw", "year", "legacy.creation_year_text",
      "subject", "legacy.subject", "institution", "legacy.collection_institution",
      "size", "legacy.actual_size", "material", "legacy.painting_material",
      "number", "source.external_catalogue_id", "source", "admin.source", "rights", "admin.rights");

   private record Prepared(Candidate row, UUID painting, UUID asset, String filename, String uri) {}

   private final CatalogAdminImports imports;
   private final CatalogAdminAccounts accounts;
   private final NamedParameterJdbcTemplate jdbc;

   CatalogAdminPublication(CatalogAdminImports imports) {
      this.imports = imports;
      this.accounts = imports.accounts;
      this.jdbc = imports.jdbc;
   }

   Receipt publish(Authentication actor, UUID id, UUID request, List<Integer> selection, long version) {
      accounts.requireAdministrator(actor);
      List<Integer> rows = validateSelection(request, selection);
      var existing = imports.receipt(id, request);
      if (existing != null) return replay(existing, rows);

      Draft draft = imports.draft(id, false);
      if (draft.summary().version() != version) {
         existing = imports.receipt(id, request);
         if (existing != null) return replay(existing, rows);
         CatalogAdminImports.requireVersion(draft, version);
      }
      var snapshot = imports.snapshot(draft);
      var requested = new HashSet<>(rows);
      var selected = snapshot.rows().stream().filter(row -> requested.contains(row.row().row())).toList();
      if (selected.size() != rows.size() || selected.stream().anyMatch(row -> !row.row().state().equals("READY"))) {
         // The original response may have been lost while the same request was committing.
         existing = imports.receipt(id, request);
         if (existing != null) return replay(existing, rows);
         throw conflict("所选行中有未通过校验或已发布的作品，请刷新复核。");
      }

      UUID batch = stableId("artlive:admin:" + id + ":" + request);
      List<Prepared> prepared = new ArrayList<>();
      for (var entry : selected) {
         Candidate candidate = entry.candidate();
         UUID painting = stableId(candidate.sourceKey() + ":painting");
         UUID asset = stableId(candidate.sourceKey() + ":image");
         String file = imports.files.preparePublished(id, batch, asset, candidate.image());
         prepared.add(new Prepared(candidate, painting, asset, file, "admin-catalog://" + batch + "/r1/" + file));
      }
      String manifest = accounts.encode(Map.of("importId", id, "requestId", request, "sheet", draft.mapping().sheet(),
         "workbookSha256", draft.workbookHash(), "source", draft.summary().source(), "rows", rows,
         "images", prepared.stream().map(item -> Map.of("row", item.row().row(), "sha256", item.row().image().sha256())).toList()));
      int[] headerPosition = {0};
      var header = snapshot.book().header(draft.mapping());
      var fields = CatalogAdminWorkbook.fields().stream().filter(field -> FIELD_KEYS.containsKey(field.key())).toList();
      try {
         return accounts.write(actor, operator -> {
            Draft current = imports.draft(id, true);
            Receipt prior = imports.receipt(id, request);
            if (prior != null) return replay(prior, rows);
            CatalogAdminImports.requireVersion(current, version);
            var batchParams = Map.of("batch", batch, "label", current.summary().label(), "source", current.summary().source(),
               "manifest", manifest, "fingerprint", CatalogAdminImports.sha(manifest), "summary", accounts.encode(Map.of("rows", rows.size())));
            jdbc.update("""
                INSERT INTO catalog_batches(batch_id, first_label, first_source_description)
                VALUES (:batch, :label, :source)
                """, batchParams);
            jdbc.update("""
                INSERT INTO catalog_batch_revisions(batch_id, revision, input_fingerprint, contract_version,
                   manifest_json, preview_summary, publication_status, published_at)
                VALUES (:batch, 1, :fingerprint, 'artlive.admin-catalog/v1', CAST(:manifest AS jsonb),
                   CAST(:summary AS jsonb), 'PUBLISHED', clock_timestamp())
                """, batchParams);
            var annotationColumns = draft.mapping().columns();
            var definitions = fields.stream().map(field -> new MapSqlParameterSource()
               .addValue("batch", batch).addValue("file", ANNOTATION).addValue("field", FIELD_KEYS.get(field.key()))
               .addValue("column", annotationColumns.containsKey(field.key())
                  ? header.get(annotationColumns.get(field.key())) : field.label())
               .addValue("label", field.label()).addValue("position", headerPosition[0]++)).toArray(MapSqlParameterSource[]::new);
            jdbc.batchUpdate("""
                INSERT INTO catalog_annotation_field_definitions(batch_id, revision, annotation_file_id, field_key,
                   mapping_version, original_column_name, label, value_type, field_group, display_order, visibility, filterability)
                VALUES (:batch, 1, :file, :field, 'admin-v1', :column, :label, 'text', 'catalog', :position, 'public', 'none')
                """, definitions);
            jdbc.update("""
                INSERT INTO catalog_admin_publications(import_id, request_id, batch_id, row_numbers)
                VALUES (:id, :request, :batch, CAST(:rows AS jsonb))
                """, Map.of("id", id, "request", request, "batch", batch, "rows", accounts.encode(rows)));
            writeRows(current, request, batch, prepared, fields, header);
            jdbc.update("INSERT INTO catalog_batch_current_revisions(batch_id, revision) VALUES (:batch, 1)", batchParams);
            imports.changed(id);
            accounts.audit(operator, "PUBLISH_PAINTINGS", id.toString(),
               Map.of("batchId", batch, "requestId", request, "count", rows.size(), "rows", rows));
            return imports.receipt(id, request);
         });
      } catch (DuplicateKeyException error) {
         throw conflict("有作品已由另一批次发布，请刷新查重结果。");
      }
   }

   private void writeRows(Draft draft, UUID request, UUID batch, List<Prepared> entries,
                          List<CatalogAdminWorkbook.Field> fields, CatalogAdminWorkbook.Row header) {
      var params = entries.stream().map(item -> parameters(draft, request, batch, item)).toArray(MapSqlParameterSource[]::new);
      jdbc.batchUpdate("""
          INSERT INTO catalog_identity_reservations(batch_id, source_record_key, painting_id, image_asset_id)
          VALUES (:batch, :key, :painting, :asset)
          """, params);
      jdbc.batchUpdate("""
          INSERT INTO catalog_media_assets(public_id, storage_uri, relative_path, content_sha256, source_batch_id,
             source_revision, media_status)
          VALUES (:asset, :uri, :path, :hash, :batch, 1, 'ACTIVE')
          """, params);
      jdbc.batchUpdate("""
          INSERT INTO catalog_paintings(public_id, current_batch_id, current_revision, image_asset_id, image_display_status,
             catalog_status, title, author_name, category)
          VALUES (:painting, :batch, 1, :asset, 'READY', 'ACTIVE', :title, :author, :category)
          """, params);
      jdbc.batchUpdate("""
          INSERT INTO catalog_source_records(batch_id, revision, annotation_file_id, record_number, source_record_key,
             record_state, proposed_painting_id, proposed_image_asset_id, painting_id, image_asset_id, image_resolution,
             image_relative_path, image_storage_uri, image_content_sha256, raw_record, issues)
          VALUES (:batch, 1, :file, :number, :key, 'VALID', :painting, :asset, :painting, :asset, 'MATCHED',
             :path, :uri, :hash, CAST(:raw AS jsonb), '[]'::jsonb)
          """, params);
      jdbc.batchUpdate("""
          INSERT INTO catalog_admin_published_rows(import_id, request_id, row_number, source_key, painting_id)
          VALUES (:id, :request, :number, :key, :painting)
          """, params);

      List<MapSqlParameterSource> values = new ArrayList<>();
      var columns = draft.mapping().columns();
      for (Prepared item : entries) {
         for (var field : fields) {
            var position = columns.get(field.key());
            String value = item.row().values().getOrDefault(field.key(), "");
            String raw = position == null ? "" : item.row().raw().getOrDefault(position, "");
            if (value.isBlank() && field.key().equals("source")) value = raw = draft.summary().source();
            if (value.isBlank() && field.key().equals("rights")) value = raw = draft.summary().rights();
            if (value.isBlank()) continue;
            values.add(new MapSqlParameterSource().addValue("batch", batch).addValue("file", ANNOTATION)
               .addValue("row", item.row().row()).addValue("field", FIELD_KEYS.get(field.key()))
               .addValue("column", position == null ? field.label() : header.get(position))
               .addValue("raw", raw).addValue("value", value));
         }
      }
      jdbc.batchUpdate("""
          INSERT INTO catalog_annotation_revisions(batch_id, revision, annotation_file_id, record_number, field_key,
             original_column_name, raw_value, normalized_value, value_status, assertion_status)
          VALUES (:batch, 1, :file, :row, :field, :column, :raw, :value, 'PRESENT', 'UNSPECIFIED')
          """, values.toArray(MapSqlParameterSource[]::new));
   }

   private MapSqlParameterSource parameters(Draft draft, UUID request, UUID batch, Prepared item) {
      var row = item.row();
      return new MapSqlParameterSource().addValue("id", draft.id()).addValue("request", request)
         .addValue("batch", batch).addValue("file", ANNOTATION).addValue("number", row.row()).addValue("key", row.sourceKey())
         .addValue("painting", item.painting()).addValue("asset", item.asset()).addValue("uri", item.uri())
         .addValue("path", item.filename()).addValue("hash", row.image().sha256())
         .addValue("title", row.values().get("title")).addValue("author", emptyToNull(row.values().get("author")))
         .addValue("category", emptyToNull(row.values().get("category")))
         .addValue("raw", accounts.encode(Map.of("sheet", draft.mapping().sheet(), "row", row.row(), "cells", row.raw(),
            "imagePath", row.image().path(), "workbookSha256", draft.workbookHash())));
   }

   void withdraw(Authentication actor, UUID id, UUID painting) {
      accounts.write(actor, operator -> {
         imports.draft(id, true);
         var key = Map.of("id", id, "painting", painting);
         int count = jdbc.update("""
             UPDATE catalog_admin_published_rows SET withdrawn_at = clock_timestamp()
              WHERE import_id = :id AND painting_id = :painting AND withdrawn_at IS NULL
             """, key);
         if (count == 0) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM catalog_admin_published_rows WHERE import_id = :id AND painting_id = :painting)
                """, key, Boolean.class))) return null;
            throw missing("该作品不属于此导入任务。");
         }
         jdbc.update("""
             UPDATE catalog_paintings SET catalog_status = 'INCOMPLETE', updated_at = clock_timestamp()
              WHERE public_id = :painting
             """, key);
         imports.changed(id);
         accounts.audit(operator, "WITHDRAW_PAINTING", painting.toString(), Map.of("importId", id));
         return null;
      });
   }

   private static String emptyToNull(String value) {
      return value == null || value.isBlank() ? null : value;
   }

   private static UUID stableId(String value) {
      return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
   }

   private static Receipt replay(Receipt receipt, List<Integer> rows) {
      if (!receipt.rows().equals(rows)) throw conflict("此发布编号已用于另一组作品。");
      return receipt;
   }

   private static List<Integer> validateSelection(UUID request, List<Integer> rows) {
      if (request == null || rows == null || rows.isEmpty() || rows.size() > CatalogAdminImports.MAX_PUBLISH_ROWS
            || rows.stream().anyMatch(row -> row == null || row < 1) || new HashSet<>(rows).size() != rows.size()) {
         throw invalid("请选择 1 至 500 行互不重复的作品发布。");
      }
      return rows.stream().sorted().toList();
   }
}
