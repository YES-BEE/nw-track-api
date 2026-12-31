package com.yesbee.nwtrack.masterdata;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

class TrolleyImportWorkbookTest {
    @TempDir Path temp;

    @Test void givenTextIdentifiersWhenParsingThenZerosAndExcelRowNumbersArePreserved() throws Exception {
        Path file = workbook("T001", "", "00012345", false);
        var rows = new ArrayList<TrolleyImportWorkbook.InputRow>();
        new TrolleyImportWorkbook().read(file, rows::add, temp);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().rowNumber()).isEqualTo(2);
        assertThat(rows.getFirst().code()).isEqualTo("T001");
        assertThat(rows.getFirst().uid()).isEqualTo("00012345");
        assertThat(rows.getFirst().issues()).isEmpty();
    }

    @Test void givenNumericUidAndFormulaWhenParsingThenBothIssuesAreExplained() throws Exception {
        Path file = workbook("T001", "T001", "", true);
        var rows = new ArrayList<TrolleyImportWorkbook.InputRow>();
        new TrolleyImportWorkbook().read(file, rows::add, temp);
        assertThat(rows.getFirst().issues()).extracting(TrolleyImportWorkbook.Issue::code)
                .contains("TEXT_REQUIRED", "FORMULA_NOT_ALLOWED");
    }

    @Test void givenTheTemplateWhenFilledAndParsedThenNoReportColumnsAreRequired() throws Exception {
        Path file = temp.resolve("template.xlsx");
        try (var output = Files.newOutputStream(file)) {
            new TrolleyImportWorkbook().template(output);
        }
        try (var workbook = new XSSFWorkbook(file.toFile())) {
            assertThat(workbook.getSheetAt(0).getSheetName()).isEqualTo("Data");
            var header = workbook.getSheet("Data").getRow(0);
            assertThat(header.getPhysicalNumberOfCells()).isEqualTo(3);
            assertThat(header.getCell(0).getStringCellValue()).isEqualTo("Trolley Code");
            assertThat(header.getCell(1).getStringCellValue()).isEqualTo("Tag Name");
            assertThat(header.getCell(2).getStringCellValue()).isEqualTo("Physical Tag UID");
            assertThat(workbook.getSheet("Errors")).isNull();
            var row = workbook.getSheet("Data").createRow(1);
            row.createCell(0).setCellValue("T001");
            Path filled = temp.resolve("filled.xlsx");
            try (var output = Files.newOutputStream(filled)) { workbook.write(output); }
            var rows = new ArrayList<TrolleyImportWorkbook.InputRow>();
            new TrolleyImportWorkbook().read(filled, rows::add, temp);
            assertThat(rows).hasSize(1);
            assertThat(rows.getFirst().uid()).isEmpty();
        }
    }

    @Test void givenAnUploadWhenCheckingItsBoundaryThenOnlyXlsxUpTo500MbIsAccepted() {
        assertThatCode(() -> TrolleyImportWorkbook.checkUpload("fleet.xlsx", 500_000_000L)).doesNotThrowAnyException();
        assertThatThrownBy(() -> TrolleyImportWorkbook.checkUpload("fleet.xlsx", 500_000_001L)).hasMessageContaining("500 MB");
        for (String name : List.of("fleet.csv", "fleet.xls", "fleet.xlsx.exe")) {
            assertThatThrownBy(() -> TrolleyImportWorkbook.checkUpload(name, 1)).hasMessageContaining(".xlsx");
        }
    }

    @Test void givenTheDownloadedTemplateThenNewIdentifierCellsDefaultToText() throws Exception {
        Path file=temp.resolve("column-styles.xlsx");
        try(var out=Files.newOutputStream(file)) { new TrolleyImportWorkbook().template(out); }
        try(var wb=new XSSFWorkbook(file.toFile())) {
            for(int column=0;column<3;column++) {
                assertThat(wb.getSheet("Data").getColumnStyle(column)).isNotNull();
                assertThat(wb.getSheet("Data").getColumnStyle(column).getDataFormatString()).isEqualTo("@");
            }
        }
    }

    @Test void givenOversizedWorkbookMetadataThenItIsRejectedBeforePoiLoadsItsDocumentModel() throws Exception {
        Path file=temp.resolve("metadata.xlsx");
        try(var zip=new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write(new byte[1_000_001]); zip.closeEntry();
        }
        assertThatThrownBy(() -> new TrolleyImportWorkbook().read(file,row -> {},temp)).hasMessageContaining("metadata");
    }

    private Path workbook(String code, String name, String uid, boolean invalid) throws Exception {
        Path file = Files.createTempFile(temp, "fleet", ".xlsx");
        try (var workbook = new XSSFWorkbook(); var output = Files.newOutputStream(file)) {
            var sheet = workbook.createSheet("Data");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("Trolley Code");
            header.createCell(1).setCellValue("Tag Name");
            header.createCell(2).setCellValue("Physical Tag UID");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue(code);
            if (invalid) {
                row.createCell(1).setCellFormula("\"T001\"");
                row.createCell(2).setCellValue(12345);
            } else {
                row.createCell(1).setCellValue(name);
                row.createCell(2).setCellValue(uid);
            }
            workbook.write(output);
        }
        return file;
    }
}
