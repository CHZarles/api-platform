package platform.api.invocation;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.api.invocation.InvocationModels.RecordCursor;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;

@RestController
class InvocationRecordController {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Pattern TIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T(?:[01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d(?:\\.\\d{1,6})?Z");
    private final InvocationRecordService records;

    // 查询只依赖记录元数据，不接触调用凭证或上游客户端。
    InvocationRecordController(InvocationRecordService records) {
        this.records = records;
    }

    // 会话决定唯一归属，所有非法输入在读取前拒绝。
    @GetMapping(path = "/api/invocation-records", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> listOwn(HttpServletRequest request, @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        RecordCursor cursor;
        try {
            if (request.getInputStream().read() != -1) throw InvocationProblem.invalidRequest();
            cursor = cursor(request.getQueryString());
        } catch (InvocationProblem | DateTimeParseException failure) {
            return ResponseEntity.badRequest().body(new ErrorResponses.ErrorResponse(
                    "INVALID_REQUEST", "请求格式有误。", ErrorResponses.requestId(request)));
        }
        try {
            return ResponseEntity.ok(records.listOwn(actor.getUserId(), cursor));
        } catch (RuntimeException failure) {
            return ResponseEntity.status(503).body(new ErrorResponses.ErrorResponse(
                    "INVOCATION_RECORD_READ_FAILED", "暂时无法读取调用记录，请稍后重试。", ErrorResponses.requestId(request)));
        }
    }

    // 严格解码一次，只允许同时提交规范 UTC 时间和小写 UUID v4。
    private static RecordCursor cursor(String query) {
        var parameters = InvocationInput.decode(query);
        if (parameters.isEmpty()) return null;
        if (!parameters.keySet().equals(Set.of("beforeTime", "beforeId"))) throw InvocationProblem.invalidRequest();
        String time = parameters.get("beforeTime");
        String id = parameters.get("beforeId");
        if (!TIME.matcher(time).matches() || !ID.matcher(id).matches()) throw InvocationProblem.invalidRequest();
        return new RecordCursor(Instant.parse(time), UUID.fromString(id));
    }
}
