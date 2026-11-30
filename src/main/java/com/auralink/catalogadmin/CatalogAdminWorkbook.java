package com.auralink.catalogadmin;

import static com.auralink.catalogadmin.CatalogAdminError.invalid;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

final class CatalogAdminWorkbook {
   private static final int MAX_ROWS = 5001;
   private static final int MAX_COLUMNS = 128;
   private static final int MAX_SHEETS = 20;
   private static final int MAX_CELLS = 300_000;
   private static final int MAX_CHARACTERS = 4_000_000;
   private static final int PREVIEW_ROWS = 12;
   private static final int MAX_SUGGESTED_HEADER_ROWS = 4;
   private static final int MAX_HEADER_ROWS = 8;
   private static final List<Field> FIELDS = List.of(
      new Field("title", "画名", List.of("画名", "画作名称", "作品名称", "正式名称", "作品标题", "作品名", "名称", "标题", "title")),
      new Field("image", "图片文件名", List.of("图片文件名", "高清原图文件名", "图像存储名称", "图片路径", "图片名称", "原图文件名", "文件名称", "image", "filename")),
      new Field("number", "来源编号", List.of("来源编号", "入库编号", "馆藏编号", "作品编号", "源作品序号", "编号", "序号", "catalogid")),
      new Field("author", "作者", List.of("作者姓名", "作者", "画家", "作者名", "author", "artist")),
      new Field("category", "分类", List.of("分类", "画作分类", "作品分类", "category")),
      new Field("dynasty", "朝代", List.of("朝代", "创作朝代", "dynasty")),
      new Field("year", "创作年份", List.of("创作年份", "创作年代", "作品年代", "年代", "year")),
      new Field("subject", "题材", List.of("题材", "主题材", "主题", "subject")),
      new Field("institution", "收藏机构", List.of("收藏机构", "馆藏机构", "收藏单位", "馆藏", "institution")),
      new Field("size", "实际尺寸", List.of("实际尺寸", "尺寸", "size")),
      new Field("material", "材料", List.of("作品材料与载体", "绘画材料", "材质", "材料", "material")),
      new Field("source", "来源说明", List.of("来源说明", "来源", "资料来源", "source")),
      new Field("rights", "授权说明", List.of("授权说明", "授权", "版权说明", "版权", "rights"))
   );

   record Field(String key, String label, List<String> aliases) {}
   record Mapping(String sheet, int headerRow, Map<String, Integer> columns, Integer headerStartRow) {
      Mapping {
         if (headerStartRow == null) headerStartRow = headerRow;
      }
   }
   record SheetPreview(String name, int rowCount, List<Row> preview) {}
   record Row(int number, Map<Integer, String> cells) {
      String get(int column) {
         return cells.getOrDefault(column, "");
      }
   }

   private record Sheet(String name, List<Row> rows) {}

   private final Map<String, Sheet> sheets;

   private CatalogAdminWorkbook(Map<String, Sheet> sheets) {
      this.sheets = sheets;
   }

   static CatalogAdminWorkbook read(InputStream input) {
      Map<String, Sheet> sheets = new LinkedHashMap<>();
      var formatter = new DataFormatter(Locale.ROOT);
      formatter.setUseCachedValuesForFormulaCells(true);
      int cells = 0;
      int characters = 0;
      try (var workbook = new XSSFWorkbook(input)) {
         if (workbook.getNumberOfSheets() > MAX_SHEETS) {
            throw invalid("Excel 最多支持 " + MAX_SHEETS + " 个工作表。");
         }
         for (int index = 0; index < workbook.getNumberOfSheets(); index++) {
            if (workbook.isSheetHidden(index) || workbook.isSheetVeryHidden(index)) continue;
            var sheet = workbook.getSheetAt(index);
            List<Row> rows = new ArrayList<>();
            for (var sourceRow : sheet) {
               Map<Integer, String> values = new LinkedHashMap<>();
               for (var cell : sourceRow) {
                  if (++cells > MAX_CELLS) throw invalid("Excel 单元格数量过多。");
                  String value = formatter.formatCellValue(cell);
                  if (value.isBlank()) continue;
                  characters += value.length();
                  if (sourceRow.getRowNum() >= MAX_ROWS || cell.getColumnIndex() >= MAX_COLUMNS
                        || value.length() > 8000 || characters > MAX_CHARACTERS) {
                     throw invalid("Excel 超出首版支持的行数、列数或文本长度。");
                  }
                  values.put(cell.getColumnIndex(), value);
               }
               if (!values.isEmpty()) rows.add(new Row(sourceRow.getRowNum() + 1, Collections.unmodifiableMap(values)));
            }
            if (!rows.isEmpty()) sheets.put(sheet.getSheetName(), new Sheet(sheet.getSheetName(), List.copyOf(rows)));
         }
      } catch (com.auralink.api.v1.error.ApiV1Exception error) {
         throw error;
      } catch (IOException | RuntimeException error) {
         throw invalid("无法读取 Excel，请上传可打开且未加密的 .xlsx 文件。");
      }
      if (sheets.isEmpty()) throw invalid("Excel 没有可用的数据行。");
      return new CatalogAdminWorkbook(Collections.unmodifiableMap(sheets));
   }

   static List<Field> fields() {
      return FIELDS;
   }

   List<SheetPreview> previews() {
      return sheets.values().stream().map(sheet -> new SheetPreview(sheet.name(), sheet.rows().size(),
         sheet.rows().stream().limit(PREVIEW_ROWS).toList())).toList();
   }

   Mapping suggest() {
      Mapping best = null;
      int highest = -1;
      int bestSpan = Integer.MAX_VALUE;
      for (var sheet : sheets.values()) {
         var rows = sheet.rows();
         for (int from = 0; from < Math.min(rows.size(), 40); from++) {
            for (int to = from; to < rows.size(); to++) {
               int span = rows.get(to).number() - rows.get(from).number() + 1;
               if (span > MAX_SUGGESTED_HEADER_ROWS) break;
               var columns = suggestColumns(rows.subList(from, to + 1));
               int score = columns.size() + (columns.containsKey("title") ? 4 : 0)
                  + (columns.containsKey("image") ? 5 : 0) + (columns.containsKey("number") ? 2 : 0);
               if (to + 1 < rows.size() && looksLikeData(rows.get(to + 1), columns)) score += 3;
               if (score > highest || score == highest && span < bestSpan) {
                  best = new Mapping(sheet.name(), rows.get(to).number(), columns, rows.get(from).number());
                  highest = score;
                  bestSpan = span;
               }
            }
         }
      }
      return best;
   }

   List<Row> rows(Mapping mapping) {
      validate(mapping);
      return sheets.get(mapping.sheet()).rows().stream()
         .filter(row -> row.number() > mapping.headerRow()).toList();
   }

   Row header(Mapping mapping) {
      var sheet = sheets.get(mapping.sheet());
      int start = mapping.headerStartRow();
      int end = mapping.headerRow();
      if (sheet == null || start < 1 || end < start || end - start >= MAX_HEADER_ROWS) {
         throw invalid("请选择有效的表头范围，最多 8 行。");
      }
      var rows = sheet.rows().stream().filter(row -> row.number() >= start && row.number() <= end).toList();
      if (rows.isEmpty() || rows.get(rows.size() - 1).number() != end) {
         throw invalid("所选表头结束行为空或不存在。");
      }
      Map<Integer, String> cells = new LinkedHashMap<>();
      rows.forEach(row -> cells.putAll(row.cells()));
      for (Field field : FIELDS) {
         Integer column = mapping.columns().get(field.key());
         if (column == null) continue;
         // Keep the real field name when a later tier contains an example or description.
         for (Row row : rows) {
            String value = row.get(column);
            if (field.aliases().contains(headerKey(value))) cells.put(column, value);
         }
      }
      return new Row(end, Collections.unmodifiableMap(cells));
   }

   private void validate(Mapping mapping) {
      if (mapping == null || mapping.sheet() == null || !sheets.containsKey(mapping.sheet())
            || mapping.columns() == null) {
         throw invalid("请选择有效的工作表和列映射。");
      }
      var columns = mapping.columns();
      var header = header(mapping);
      if (!columns.containsKey("title") || !(columns.containsKey("image") || columns.containsKey("number"))) {
         throw invalid("请映射画名，以及图片文件名或来源编号。");
      }
      Set<Integer> used = new LinkedHashSet<>();
      for (var entry : columns.entrySet()) {
         Integer column = entry.getValue();
         if (column == null || column < 0 || column >= MAX_COLUMNS || !used.add(column)
               || FIELDS.stream().noneMatch(field -> field.key().equals(entry.getKey()))
               || !header.cells().containsKey(column)) {
            throw invalid("列映射包含无效或重复的列。");
         }
      }
   }

   private static Map<String, Integer> suggestColumns(List<Row> rows) {
      Map<String, Set<Integer>> positions = new LinkedHashMap<>();
      for (Row row : rows) {
         row.cells().forEach((column, value) ->
            positions.computeIfAbsent(headerKey(value), ignored -> new LinkedHashSet<>()).add(column));
      }
      Map<String, Integer> result = new LinkedHashMap<>();
      Set<Integer> used = new LinkedHashSet<>();
      for (Field field : FIELDS) {
         for (String alias : field.aliases()) {
            var matches = positions.get(alias);
            if (matches == null) continue;
            var available = matches.stream().filter(column -> !used.contains(column)).toList();
            if (available.size() == 1) {
               int column = available.get(0);
               result.put(field.key(), column);
               used.add(column);
            }
            if (!available.isEmpty()) break;
         }
      }
      return result;
   }

   private static boolean looksLikeData(Row row, Map<String, Integer> columns) {
      Integer title = columns.get("title");
      Integer identity = columns.getOrDefault("image", columns.get("number"));
      if (title == null || identity == null) return false;
      String name = headerKey(row.get(title));
      String reference = headerKey(row.get(identity));
      return !name.isBlank() && !reference.isBlank()
         && FIELDS.stream().noneMatch(field -> field.aliases().contains(name) || field.aliases().contains(reference));
   }

   private static String headerKey(String text) {
      return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
         .replaceFirst("\\([^()]*[a-z][^()]*\\)\\s*$", "").replaceAll("[\\p{Z}\\s]+", "");
   }

   static String fileKey(String text) {
      return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
         .replace('\\', '/').strip().replaceAll("[\\p{Z}\\s]+", " ")
         .replaceAll(" *([()]) *", "$1");
   }

   static final class ImageIndex {
      private final Set<String> paths;
      private final Map<String, List<String>> normalizedPaths = new LinkedHashMap<>();
      private final Map<String, List<String>> names = new LinkedHashMap<>();
      private final Map<String, List<String>> stems = new LinkedHashMap<>();

      ImageIndex(List<String> paths) {
         this.paths = new LinkedHashSet<>(paths);
         for (String path : this.paths) {
            String normalized = fileKey(path);
            String name = basename(normalized);
            collect(normalizedPaths, normalized, path);
            collect(names, name, path);
            int dot = name.lastIndexOf('.');
            if (dot > 0) collect(stems, name.substring(0, dot), path);
         }
      }

      List<String> match(String reference) {
         String raw = reference.replace('\\', '/').strip();
         String normalized = fileKey(raw);
         if (normalized.isBlank()) return List.of();
         if (raw.contains("/") && paths.contains(raw)) return List.of(raw);
         if (normalized.contains("/")) {
            var found = normalizedPaths.get(normalized);
            if (found != null) return List.copyOf(found);
         }
         String name = basename(normalized);
         var found = names.get(name);
         if (found == null) found = stems.get(name);
         return found == null ? List.of() : List.copyOf(found);
      }

      private static void collect(Map<String, List<String>> index, String key, String value) {
         index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
      }

      private static String basename(String value) {
         return value.substring(value.lastIndexOf('/') + 1);
      }
   }
}
