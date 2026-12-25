package br.com.lumilivre.api.utils;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class ExcelUtilsTest {

    /** O resultado guardado de uma fórmula é lido como a célula que tem o mesmo valor. */
    @Test
    void aFormulaIsReadByTheTypeOfItsResult() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Cell cell = workbook.createSheet().createRow(0).createCell(0);
            cell.setCellFormula("1=1");

            cell.setCellValue(true);
            assertThat(ExcelUtils.getString(cell)).isEqualTo("true");
            cell.setCellValue(3);
            assertThat(ExcelUtils.getString(cell)).isEqualTo("3");
            cell.setCellValue(" text ");
            assertThat(ExcelUtils.getString(cell)).isEqualTo("text");
            cell.setCellValue("");
            assertThat(ExcelUtils.getString(cell)).isEmpty();
            cell.setCellErrorValue(FormulaError.DIV0.getCode());
            assertThat(ExcelUtils.getString(cell)).isEmpty();
        }
    }
}
