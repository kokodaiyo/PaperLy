package cn.paperly.report;

import cn.paperly.common.*;
import cn.paperly.documents.ReportData;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipInputStream;

@Component
public class CourseExcel {
    public record Row(int rowNumber, String name, BigDecimal credits, String grade, List<ApiError.Detail> errors) {
        public ReportData.Course course() { return new ReportData.Course(name, credits, grade); }
    }
    public List<Row> read(Path path) {
        try {
            checkZip(path);
            try (var book = new XSSFWorkbook(path.toFile())) {
                if (book.getNumberOfSheets() == 0) throw invalid("表格没有工作表");
                var sheet = book.getSheetAt(0); var format = new DataFormatter(Locale.ROOT);
                if (sheet.getNumMergedRegions() > 0 || sheet.getLastRowNum() > 10000) throw invalid("课程表不接受合并单元格，最多扫描 10000 行，请使用统一模板");
                var header = sheet.getRow(0);
                var labels = List.of("课程名称", "学分", "成绩");
                if (header == null) throw invalid("缺少课程表头");
                for (int i = 0; i < 3; i++) if (!labels.get(i).equals(format.formatCellValue(header.getCell(i)).strip())) throw invalid("第一行应依次为：课程名称、学分、成绩");
                for (int i = 3; i < header.getLastCellNum(); i++) if (!format.formatCellValue(header.getCell(i)).isBlank()) throw invalid("课程表只允许三列");
                var result = new ArrayList<Row>();
                for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                    var row = sheet.getRow(i); if (row == null) continue;
                    boolean blank = true;
                    for (var cell : row) if (!format.formatCellValue(cell).isBlank()) { blank = false; break; }
                    if (blank) continue;
                    if (result.size() >= 1000) throw invalid("每次最多导入 1000 条课程记录");
                    var errors = new ArrayList<ApiError.Detail>(); var values = new ArrayList<String>();
                    String[] fields = {"name", "credits", "grade"};
                    for (int c = 0; c < 3; c++) {
                        Cell cell = row.getCell(c); String value = format.formatCellValue(cell).strip(); values.add(value);
                        if (value.isBlank()) errors.add(new ApiError.Detail(fields[c], labels.get(c) + "不能为空"));
                        if (cell != null && (cell.getCellType() == CellType.FORMULA || cell.getCellType() == CellType.ERROR || cell.getCellType() == CellType.BOOLEAN || cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)))
                            errors.add(new ApiError.Detail(fields[c], "请使用普通文字或数字，不接受公式、日期、错误值和布尔值"));
                    }
                    for (int c = 3; c < row.getLastCellNum(); c++) if (!format.formatCellValue(row.getCell(c)).isBlank()) { errors.add(new ApiError.Detail("row", "课程表只允许三列")); break; }
                    String name = values.get(0), grade = values.get(2); BigDecimal credits = null;
                    if (name.length() > 300) errors.add(new ApiError.Detail("name", "课程名称最多 300 字"));
                    if (grade.length() > 40) errors.add(new ApiError.Detail("grade", "成绩最多 40 字"));
                    try {
                        credits = new BigDecimal(values.get(1));
                        if (credits.signum() <= 0 || credits.compareTo(new BigDecimal("999999")) > 0 || credits.remainder(new BigDecimal("0.5")).signum() != 0) throw new NumberFormatException();
                    } catch (NumberFormatException e) { errors.add(new ApiError.Detail("credits", "学分须大于 0、为 0.5 的整数倍且不超过 999999")); }
                    if (!grade.isBlank()) try { ReportData.passes(grade); } catch (cn.paperly.documents.DocumentException e) { errors.add(new ApiError.Detail("grade", e.getMessage())); }
                    result.add(new Row(i + 1, name, credits, grade, errors));
                }
                if (result.isEmpty()) throw invalid("请在表头下填写课程");
                var groups = new HashMap<String, List<Row>>();
                for (var row : result) groups.computeIfAbsent(row.name(), k -> new ArrayList<>()).add(row);
                for (var group : groups.values()) if (group.size() > 1 && group.stream().allMatch(r -> r.errors().isEmpty())) {
                    if (group.stream().filter(r -> ReportData.passes(r.grade())).count() != 1)
                        group.forEach(r -> r.errors().add(new ApiError.Detail("grade", "同名重修课程必须恰好有一条及格，其余均不及格")));
                }
                return result;
            }
        } catch (ApiException e) { throw e; }
        catch (Exception e) { throw new ApiException(HttpStatus.BAD_REQUEST, "UNREADABLE_EXCEL", "课程 Excel 损坏、加密或不是有效 .xlsx，请重新保存后上传"); }
    }
    private void checkZip(Path path) throws IOException {
        int entries = 0; long total = 0;
        try (var zip = new ZipInputStream(Files.newInputStream(path))) {
            java.util.zip.ZipEntry entry; byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > 2048 || entry.getName().toLowerCase(Locale.ROOT).contains("vbaproject") || entry.getName().startsWith("xl/embeddings/")) throw invalid("Excel 内容过多或含宏、附件");
                long size = 0; int n;
                while ((n = zip.read(buffer)) != -1) { size += n; total += n; if (size > 32L * 1024 * 1024 || total > 64L * 1024 * 1024) throw invalid("Excel 解压内容过大"); }
            }
        }
        if (entries == 0) throw invalid("请使用有效的 .xlsx 文件");
    }
    private ApiException invalid(String message) { return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EXCEL", message); }
}
