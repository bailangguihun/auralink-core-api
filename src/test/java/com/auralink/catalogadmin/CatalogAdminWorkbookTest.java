package com.auralink.catalogadmin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class CatalogAdminWorkbookTest {
   @Test
   void detectsNonDefaultSheetAndHeaderAndPreservesDisplayedIdentifiers() throws Exception {
      var data = new ByteArrayOutputStream();
      try (var workbook = new XSSFWorkbook()) {
         workbook.createSheet("使用说明").createRow(0).createCell(0).setCellValue("请查看第二张表");
         var sheet = workbook.createSheet("馆藏");
         sheet.createRow(0).createCell(0).setCellValue("某馆目录");
         var header = sheet.createRow(2);
         header.createCell(0).setCellValue("图像存储名称");
         header.createCell(1).setCellValue("画 作 名 称");
         header.createCell(2).setCellValue("编号");
         var row = sheet.createRow(3);
         row.createCell(0).setCellValue("12 （1）.JPG");
         row.createCell(1).setCellValue("山水");
         var format = workbook.createCellStyle();
         format.setDataFormat(workbook.createDataFormat().getFormat("0000"));
         row.createCell(2).setCellValue(12);
         row.getCell(2).setCellStyle(format);
         workbook.write(data);
      }

      var workbook = CatalogAdminWorkbook.read(new ByteArrayInputStream(data.toByteArray()));
      var suggestion = workbook.suggest();
      assertThat(suggestion.sheet()).isEqualTo("馆藏");
      assertThat(suggestion.headerRow()).isEqualTo(3);
      assertThat(suggestion.columns()).containsEntry("title", 1).containsEntry("number", 2);
      assertThat(workbook.rows(suggestion).get(0).get(2)).isEqualTo("0012");
   }

   @Test
   void recognizesGroupedBilingualHeadersAndStartsAtTheFirstDataRow() throws Exception {
      var bytes = new ByteArrayOutputStream();
      try (var workbook = new XSSFWorkbook()) {
         var sheet = workbook.createSheet("元数据条目");
         var groups = sheet.createRow(0);
         groups.createCell(0).setCellValue("序号");
         groups.createCell(1).setCellValue("基本信息");
         var bilingual = sheet.createRow(1);
         bilingual.createCell(1).setCellValue("文件名称 （File Name）");
         bilingual.createCell(3).setCellValue("作品标题 （Title）");
         bilingual.createCell(5).setCellValue("作者 （Artist）");
         var leaves = sheet.createRow(2);
         leaves.createCell(3).setCellValue("正式名称");
         leaves.createCell(5).setCellValue("作者姓名");
         var notes = sheet.createRow(3);
         notes.createCell(1).setCellValue("绝对路径/相对路径");
         notes.createCell(2).setCellValue("图像存储名称");
         var data = sheet.createRow(4);
         data.createCell(0).setCellValue(1);
         data.createCell(1).setCellValue("https://example.test/record");
         data.createCell(2).setCellValue("1（1）");
         data.createCell(3).setCellValue("示例国画");
         data.createCell(5).setCellValue("测试作者");
         workbook.write(bytes);
      }

      var workbook = CatalogAdminWorkbook.read(new ByteArrayInputStream(bytes.toByteArray()));
      var suggested = workbook.suggest();
      assertThat(suggested.headerRow()).isEqualTo(4);
      assertThat(suggested.columns())
         .containsEntry("title", 3).containsEntry("image", 2).containsEntry("number", 0).containsEntry("author", 5);
      assertThat(workbook.rows(suggested)).extracting(CatalogAdminWorkbook.Row::number).containsExactly(5);
      assertThat(workbook.header(suggested).get(3)).isEqualTo("正式名称");
   }

   @Test
   void neverAutoPairsAmbiguousImagesAndPrefersAnExactRelativePath() {
      var index = new CatalogAdminWorkbook.ImageIndex(List.of("a/图（1）.JPG", "b/图(1).png"));
      assertThat(index.match("图(1)")).containsExactly("a/图（1）.JPG", "b/图(1).png");
      assertThat(index.match("a\\图（1）.JPG")).containsExactly("a/图（1）.JPG");
      assertThat(index.match("别的图")).isEmpty();
   }
}
