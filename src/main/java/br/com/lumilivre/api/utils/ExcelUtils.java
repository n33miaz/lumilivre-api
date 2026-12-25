package br.com.lumilivre.api.utils;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;

public class ExcelUtils {

    private ExcelUtils() {
    }

    /** O tipo do valor da célula; o de uma fórmula é o do resultado guardado na planilha. */
    public static CellType contentType(Cell cell) {
        if (cell == null) {
            return CellType.BLANK;
        }
        return cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
    }

    public static String getString(Cell cell) {
        if (isCellEmpty(cell))
            return "";

        return switch (contentType(cell)) {
            case STRING -> cell.getStringCellValue().trim();
            case NUMERIC -> formatNumericString(cell.getNumericCellValue());
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            default -> "";
        };
    }

    private static boolean isCellEmpty(Cell cell) {
        return cell == null || cell.getCellType() == CellType.BLANK;
    }

    private static String formatNumericString(double val) {
        long asLong = (long) val;
        return (val == asLong) ? String.valueOf(asLong) : String.valueOf(val);
    }
}