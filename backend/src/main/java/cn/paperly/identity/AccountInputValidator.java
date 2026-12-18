package cn.paperly.identity;

import cn.paperly.common.ApiError;
import jakarta.validation.Validator;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import static cn.paperly.identity.AccountDtos.*;

/** 逐个创建和 Excel 导入共用同一套账号字段校验。 */
@Component
public class AccountInputValidator {
    private final Validator validator;
    public AccountInputValidator(Validator validator) { this.validator = validator; }

    public List<ApiError.Detail> errors(CreateUserRequest request) {
        var errors = new ArrayList<ApiError.Detail>();
        validator.validate(request).stream().sorted(java.util.Comparator.comparing(v -> v.getPropertyPath().toString()))
                .forEach(v -> errors.add(new ApiError.Detail(v.getPropertyPath().toString(), v.getMessage())));
        if (request.loginName() != null && request.loginName().strip().codePoints().anyMatch(Character::isWhitespace)) {
            errors.add(new ApiError.Detail("loginName", "学工号中不能包含空白字符"));
        }
        if ("STUDENT".equals(request.role())) {
            if (blank(request.college())) errors.add(new ApiError.Detail("college", "请填写学院"));
            if (blank(request.major())) errors.add(new ApiError.Detail("major", "请填写专业"));
            if (blank(request.className())) errors.add(new ApiError.Detail("className", "请填写班级"));
        }
        return errors;
    }
    private static boolean blank(String text) { return text == null || text.isBlank(); }
}
