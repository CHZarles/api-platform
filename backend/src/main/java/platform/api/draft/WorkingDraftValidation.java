package platform.api.draft;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import platform.api.UpstreamToken;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.databind.JsonNode;
import static platform.api.draft.DraftModels.*;
import static platform.api.draft.WorkingDraftModels.*;

final class WorkingDraftValidation {
    private static final Set<String> CONFIGURATION_FIELDS = Set.of("name", "description", "method", "upstreamBaseUrl",
            "upstreamPath", "inputFields", "upstreamAuth", "upstreamToken", "timeoutSeconds", "requestExample", "responseExample");

    // 只在新接口边界包装原始配置规则，不改变初始草稿契约。
    private WorkingDraftValidation() { }

    // 建立命令保留编号和基准版本的独立错误路径。
    static CreateWorkingDraft create(JsonNode body, List<FieldError> errors) {
        DraftValidation.unexpected(body, Set.of("id", "baseVersionNumber"), "$", errors);
        JsonNode id = body.get("id");
        if (id == null || id.isNull()) DraftValidation.add(errors, "id", "REQUIRED");
        else if (!id.isString()) DraftValidation.add(errors, "id", "INVALID_TYPE");
        else if (!DraftValidation.isId(id.asText())) DraftValidation.add(errors, "id", "INVALID_FORMAT");
        long base = integer(body, "baseVersionNumber", 1, Integer.MAX_VALUE, errors);
        return errors.isEmpty() ? new CreateWorkingDraft(UUID.fromString(id.asText()), (int) base) : null;
    }

    // 整份保存只允许修订与配置对象，嵌套错误不回显未知成员。
    static SaveWorkingDraft save(JsonNode body, List<FieldError> errors) {
        DraftValidation.unexpected(body, Set.of("revision", "configuration"), "$", errors);
        long revision = integer(body, "revision", 0, 9007199254740991L, errors);
        JsonNode configuration = body.get("configuration");
        DraftContent content = null;
        Optional<UpstreamToken> replacement = Optional.empty();
        if (configuration == null) DraftValidation.add(errors, "configuration", "REQUIRED");
        else if (!configuration.isObject()) DraftValidation.add(errors, "configuration", "INVALID_TYPE");
        else {
            var nested = new ArrayList<FieldError>();
            DraftValidation.unexpected(configuration, CONFIGURATION_FIELDS, "$", nested);
            content = DraftValidation.validateContent(configuration, nested);
            replacement = DraftValidation.validateToken(configuration, nested);
            errors.addAll(configurationErrors(nested));
        }
        return errors.isEmpty() ? new SaveWorkingDraft(revision, content, replacement) : null;
    }

    // JSON 整数字面量不接受指数、小数、字符串或显式 null。
    private static long integer(JsonNode body, String field, long minimum, long maximum, List<FieldError> errors) {
        JsonNode value = body.get(field);
        if (value == null) DraftValidation.add(errors, field, "REQUIRED");
        else if (!value.isIntegralNumber()) DraftValidation.add(errors, field, "INVALID_TYPE");
        else if (!value.canConvertToLong() || value.longValue() < minimum || value.longValue() > maximum)
            DraftValidation.add(errors, field, "OUT_OF_RANGE");
        else return value.longValue();
        return 0;
    }

    // 保存和发布完整性使用相同的配置路径前缀。
    static List<FieldError> configurationErrors(List<FieldError> errors) {
        return errors.stream().map(error -> new FieldError(
                "$".equals(error.field()) ? "configuration" : "configuration." + error.field(),
                error.code(), error.message())).toList();
    }
}
