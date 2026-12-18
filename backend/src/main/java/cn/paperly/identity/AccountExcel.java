package cn.paperly.identity;

import cn.paperly.common.ApiError;
import cn.paperly.common.ApiException;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.util.*;
import java.util.zip.ZipInputStream;
import static cn.paperly.identity.AccountImportDtos.*;

@Component
public class AccountExcel {
    public static final List<String> HEADERS = List.of("身份", "学工号", "姓名", "学院", "专业", "班级");
    private static final List<String> FIELDS = List.of("role", "loginName", "name", "college", "major", "className");
    private final AccountInputValidator validator;
    private final int maxRows;
    private final long maxBytes;

    public AccountExcel(AccountInputValidator validator,
                        @Value("${paperly.account-import.max-rows:5000}") int maxRows,
                        @Value("${paperly.account-import.max-file-size:10MB}") String maxFileSize) {
        this.validator = validator; this.maxRows = maxRows; this.maxBytes = org.springframework.util.unit.DataSize.parse(maxFileSize).toBytes();
    }

    public List<ImportRow> read(MultipartFile file) {
        String fileName = file.getOriginalFilename();
        if (fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE", "请上传 .xlsx 格式的账号表格");
        }
        if (file.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_FILE", "上传的文件为空");
        if (file.getSize() > maxBytes) throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "账号表格超过上传大小限制");
        try {
            byte[] bytes = file.getBytes();
            checkArchive(bytes);
            try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
                if (workbook.getNumberOfSheets() == 0) throw invalid("表格中没有工作表");
                Sheet sheet = workbook.getSheetAt(0);
                if (sheet.getNumMergedRegions() > 0) throw invalid("账号表格不能合并单元格，请将每个账号放在独立一行");
                var formatter = new DataFormatter(Locale.ROOT);
                Row header = sheet.getRow(0);
                if (header == null) throw invalid("第一行应为身份、学工号、姓名、学院、专业、班级");
                for (int col = 0; col < HEADERS.size(); col++) {
                    Cell cell = header.getCell(col);
                    if (cell == null || cell.getCellType() == CellType.FORMULA
                            || !HEADERS.get(col).equals(formatter.formatCellValue(cell).strip())) {
                        throw invalid("第一行应依次为身份、学工号、姓名、学院、专业、班级，请使用下载的模板");
                    }
                }
                for (int col = HEADERS.size(); col < header.getLastCellNum(); col++) {
                    if (!formatter.formatCellValue(header.getCell(col)).isBlank()) throw invalid("模板只包含六列，请移除额外字段");
                }
                var rows = new ArrayList<ImportRow>();
                for (Row row : sheet) {
                    if (row.getRowNum() == 0) continue;
                    boolean empty = true;
                    for (Cell cell : row) {
                        if (cell.getCellType() == CellType.FORMULA || !formatter.formatCellValue(cell).isBlank()) { empty = false; break; }
                    }
                    if (empty) continue;
                    if (rows.size() >= maxRows) throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "TOO_MANY_ROWS", "单次最多导入 " + maxRows + " 个账号，请分批上传");
                    var errors = new ArrayList<ApiError.Detail>();
                    var values = new ArrayList<String>();
                    for (int col = 0; col < HEADERS.size(); col++) {
                        Cell cell = row.getCell(col);
                        String value = formatter.formatCellValue(cell).strip();
                        if (cell != null && cell.getCellType() == CellType.FORMULA) {
                            errors.add(new ApiError.Detail(FIELDS.get(col), HEADERS.get(col) + "不能使用公式，请粘贴为文本值"));
                        } else if (cell != null && cell.getCellType() == CellType.ERROR) {
                            errors.add(new ApiError.Detail(FIELDS.get(col), HEADERS.get(col) + "存在 Excel 错误值"));
                        }
                        if (col == 1 && cell != null && cell.getCellType() == CellType.NUMERIC) {
                            var number = java.math.BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros();
                            if (number.signum() < 0 || number.scale() > 0 || number.toPlainString().length() > 15 || DateUtil.isCellDateFormatted(cell)) {
                                errors.add(new ApiError.Detail("loginName", "数字学工号必须为不超过 15 位的非负整数，长学工号请按文本填写，避免精度丢失"));
                            } else if (!value.matches("[0-9]+")) { value = number.toPlainString(); }
                        } else if (col == 1 && cell != null && cell.getCellType() == CellType.BOOLEAN) {
                            errors.add(new ApiError.Detail("loginName", "学工号不能使用布尔值，请按文本填写"));
                        }
                        values.add(value);
                    }
                    for (int col = HEADERS.size(); col < row.getLastCellNum(); col++) {
                        if (!formatter.formatCellValue(row.getCell(col)).isBlank()) {
                            errors.add(new ApiError.Detail("row", "账号表格只允许六列，不接受密码或其他额外字段")); break;
                        }
                    }
                    String role = switch (values.get(0).toUpperCase(Locale.ROOT)) {
                        case "学生", "STUDENT" -> "STUDENT";
                        case "老师", "教师", "TEACHER" -> "TEACHER";
                        default -> values.get(0);
                    };
                    var account = new AccountDtos.CreateUserRequest(values.get(1), values.get(2), role, values.get(3), values.get(4), values.get(5));
                    errors.addAll(validator.errors(account));
                    rows.add(new ImportRow(row.getRowNum() + 1, role, values.get(1), values.get(2), values.get(3), values.get(4), values.get(5), errors));
                }
                if (rows.isEmpty()) throw invalid("表格中没有账号数据，请在表头下面填写学生或老师");
                return rows;
            }
        } catch (ApiException e) { throw e; }
        catch (IOException | RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNREADABLE_EXCEL", "文件无法读取，可能已损坏、加密或不是有效的 .xlsx 文件，请重新保存后上传");
        }
    }

    /** 在 POI 解析前约束压缩包实际解压量，防止体积很小但解压巨大的文件占满内存。 */
    private void checkArchive(byte[] bytes) throws IOException {
        long total = 0;
        int count = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > 2048) throw invalid("文件内部内容过多，请复制账号数据到新模板后上传");
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.contains("vbaproject") || name.startsWith("xl/embeddings/")) throw invalid("账号表格不能包含宏或嵌入附件，请使用普通 .xlsx 文件");
                long entryBytes = 0;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entryBytes += read; total += read;
                    if (entryBytes > 32L * 1024 * 1024 || total > 64L * 1024 * 1024) {
                        throw invalid("文件解压内容过大，请只保留账号数据并分批上传");
                    }
                }
            }
        }
        if (count == 0) throw invalid("请上传有效的 .xlsx 文件");
    }

    public byte[] template() throws IOException {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("账号");
            CellStyle text = workbook.createCellStyle(); text.setDataFormat(workbook.createDataFormat().getFormat("@"));
            CellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFillForegroundColor(IndexedColors.LIGHT_GREEN.getIndex()); headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            Font bold = workbook.createFont(); bold.setBold(true); headerStyle.setFont(bold);
            Row header = sheet.createRow(0);
            for (int col = 0; col < HEADERS.size(); col++) {
                Cell cell = header.createCell(col); cell.setCellValue(HEADERS.get(col)); cell.setCellStyle(headerStyle);
                sheet.setDefaultColumnStyle(col, text); sheet.setColumnWidth(col, (col == 0 ? 12 : 24) * 256);
            }
            sheet.createFreezePane(0, 1);
            var helper = sheet.getDataValidationHelper();
            var validation = helper.createValidation(helper.createExplicitListConstraint(new String[]{"学生", "老师"}),
                    new CellRangeAddressList(1, Math.min(maxRows, 1_048_575), 0, 0));
            validation.setShowErrorBox(true); validation.createErrorBox("身份填写有误", "请选择学生或老师"); sheet.addValidationData(validation);
            Sheet instructions = workbook.createSheet("填写说明"); instructions.setColumnWidth(0, 110 * 256);
            List<String> notes = List.of("请在第一个工作表“账号”中填写数据，不修改六列表头，不合并单元格。",
                    "身份填写学生或老师。学生必须填写学工号、姓名、学院、专业、班级，老师只需填写身份、工号、姓名。",
                    "学工号列已经设为文本，粘贴时请保持文本格式，保留前导零，不使用公式。",
                    "完全空白的行会忽略，任何一行有误时整批不导入。文件内或系统中已有相同学工号时需修正。",
                    "上传后先检查预览，再确认导入。初始密码统一为 123456，不填写密码列。",
                    "导入不会覆盖原账号、密码或指导关系。导入后在账号列表中分配导师。",
                    "当前单次最多 " + maxRows + " 个账号，文件上限 " + maxBytes / (1024 * 1024) + " MiB。模板不含示例账号，不会自动创建测试用户。");
            for (int i = 0; i < notes.size(); i++) instructions.createRow(i).createCell(0).setCellValue(notes.get(i));
            workbook.write(output); return output.toByteArray();
        }
    }
    private static ApiException invalid(String message) { return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EXCEL", message); }
}
