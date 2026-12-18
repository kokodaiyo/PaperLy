package cn.paperly.report;

import cn.paperly.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.nio.file.*;
import java.util.Locale;

final class Uploads {
    private Uploads() {}
    static Path word(MultipartFile file) throws IOException { return copy(file, ".docx", 100L * 1024 * 1024); }
    static Path copy(MultipartFile file, String extension, long max) throws IOException {
        if (file.isEmpty() || file.getOriginalFilename() == null || !file.getOriginalFilename().toLowerCase(Locale.ROOT).endsWith(extension))
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_FILE_TYPE", "请选择非空的 " + extension + " 文件");
        if (file.getSize() > max) throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "文件超过本接口大小上限");
        Path tmp = Files.createTempFile("paperly-upload-", extension);
        try (var in = file.getInputStream(); var out = Files.newOutputStream(tmp)) {
            byte[] b = new byte[65536]; long count = 0; int n;
            while ((n = in.read(b)) != -1) {
                count += n; if (count > max) throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "文件超过本接口大小上限");
                out.write(b, 0, n);
            }
        } catch (Exception e) { Files.deleteIfExists(tmp); throw e; }
        return tmp;
    }
}
