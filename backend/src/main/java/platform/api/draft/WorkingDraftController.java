package platform.api.draft;

import jakarta.persistence.PersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
public class WorkingDraftController {
    private static final String API = "/api/admin/apis/{apiId}";
    private static final String SOURCES = API + "/working-drafts";
    private static final String SOURCE = SOURCES + "/{draftId}";
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkingDraftController.class);
    private final WorkingDraftService drafts;

    // HTTP 只负责边界和映射，所有成功回执均在实际事务完成后取得。
    WorkingDraftController(WorkingDraftService drafts) {
        this.drafts = drafts;
    }

    // 建立返回实际共享来源的位置，同编号重放和不同编号合流均使用 200。
    @PostMapping(SOURCES)
    ResponseEntity<?> create(@PathVariable String apiId, HttpServletRequest request,
                             @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        paths(request, apiId);
        JsonNode body = body(request);
        var errors = new ArrayList<FieldError>();
        var command = WorkingDraftValidation.create(body, errors);
        if (!errors.isEmpty()) return validation(errors, "请检查草稿字段。", request);
        long started = System.nanoTime();
        var result = drafts.create(actor, expiry(request), UUID.fromString(apiId), command);
        String outcome = result instanceof WorkingDraftService.CreateRejected rejected ? rejected.failure().name()
                : result instanceof WorkingDraftService.Created ? "CREATED" : "EXISTING";
        log(request, actor, SOURCES, apiId, command.id().toString(), outcome, started);
        if (result instanceof WorkingDraftService.Created created)
            return ResponseEntity.status(201).header("Location", location(apiId, created.detail().id())).body(created.detail());
        if (result instanceof WorkingDraftService.Existing existing)
            return ResponseEntity.ok().header("Location", location(apiId, existing.detail().id())).body(existing.detail());
        return switch (((WorkingDraftService.CreateRejected) result).failure()) {
            case API_NOT_FOUND -> apiMissing(request);
            case ID_EXISTS -> error(409, "DRAFT_ID_EXISTS", "编号已存在，本次未新建。", request);
            case ID_CONFLICT -> error(409, "WORKING_DRAFT_ID_CONFLICT", "此编号已用于其他建立操作，请读取原工作草稿。", request);
            case API_ARCHIVED -> archived(request);
            case BASE_CONFLICT -> baseConflict(request);
            case ROLLED_BACK -> error(503, "WORKING_DRAFT_CREATE_FAILED", "本次工作草稿未建立，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "WORKING_DRAFT_CREATE_OUTCOME_UNKNOWN", "暂时无法确认建立结果，请按原编号核对。", request);
        };
    }

    // 活动槽读取和 HEAD 均无写入，空槽不会被读取请求建立。
    @GetMapping(API + "/working-draft")
    ResponseEntity<?> active(@PathVariable String apiId, HttpServletRequest request) throws IOException {
        emptyRead(request, apiId);
        try {
            return draftRead(drafts.active(UUID.fromString(apiId)), request);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 永久来源详情可在发布和下一份工作来源建立后继续读取。
    @GetMapping(SOURCE)
    ResponseEntity<?> source(@PathVariable String apiId, @PathVariable String draftId, HttpServletRequest request) throws IOException {
        emptyRead(request, apiId, draftId);
        try {
            return draftRead(drafts.find(UUID.fromString(apiId), UUID.fromString(draftId)), request);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 保存只接受完整配置及预期修订，返回递增后的同一来源。
    @PutMapping(SOURCE)
    ResponseEntity<?> save(@PathVariable String apiId, @PathVariable String draftId, HttpServletRequest request,
                           @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        paths(request, apiId, draftId);
        JsonNode body = body(request);
        var errors = new ArrayList<FieldError>();
        var command = WorkingDraftValidation.save(body, errors);
        if (!errors.isEmpty()) return validation(errors, "请检查草稿字段。", request);
        long started = System.nanoTime();
        var result = drafts.save(actor, expiry(request), UUID.fromString(apiId), UUID.fromString(draftId), command);
        String outcome = result instanceof WorkingDraftService.SaveRejected rejected ? rejected.failure().name() : "SAVED";
        log(request, actor, SOURCE, apiId, draftId, outcome, started);
        if (result instanceof WorkingDraftService.Saved saved) return ResponseEntity.ok(saved.detail());
        return switch (((WorkingDraftService.SaveRejected) result).failure()) {
            case API_NOT_FOUND -> apiMissing(request);
            case NOT_FOUND -> sourceMissing(request);
            case FROZEN -> error(409, "DRAFT_ALREADY_PUBLISHED", "此来源已形成配置版本，无法继续修改。", request);
            case API_ARCHIVED -> archived(request);
            case CONFLICT -> revisionConflict(request);
            case REVISION_LIMIT -> error(409, "DRAFT_REVISION_LIMIT", "草稿修订已达上限，无法继续修改。", request);
            case ROLLED_BACK -> error(503, "DRAFT_UPDATE_FAILED", "本次修改未保存，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "DRAFT_UPDATE_OUTCOME_UNKNOWN", "暂时无法确认此次修改，请按编号核对当前内容。", request);
        };
    }

    // 新发布和历史重放共用不可变回执，实际提交之前不返回成功。
    @PostMapping(SOURCE + "/publication")
    ResponseEntity<?> publish(@PathVariable String apiId, @PathVariable String draftId, HttpServletRequest request,
                              @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        paths(request, apiId, draftId);
        JsonNode body = body(request);
        var errors = new ArrayList<FieldError>();
        var command = DraftValidation.validatePublish(body, errors);
        if (!errors.isEmpty()) return validation(errors, "请检查发布命令。", request);
        long started = System.nanoTime();
        var result = drafts.publish(actor, expiry(request), UUID.fromString(apiId), UUID.fromString(draftId), command);
        String outcome = result instanceof WorkingDraftService.PublishRejected rejected ? rejected.failure().name()
                : result instanceof WorkingDraftService.InvalidContent ? "NOT_PUBLISHABLE" : "PUBLISHED";
        log(request, actor, SOURCE + "/publication", apiId, draftId, outcome, started);
        if (result instanceof WorkingDraftService.Published published) return ResponseEntity.ok(published.version());
        if (result instanceof WorkingDraftService.InvalidContent invalid)
            return ResponseEntity.unprocessableContent().body(new ErrorResponses.ValidationErrorResponse("DRAFT_NOT_PUBLISHABLE",
                    "请补齐草稿并保存后再发布。", ErrorResponses.requestId(request), invalid.errors()));
        return switch (((WorkingDraftService.PublishRejected) result).failure()) {
            case API_NOT_FOUND -> apiMissing(request);
            case NOT_FOUND -> sourceMissing(request);
            case API_UNPUBLISHED -> error(409, "API_NOT_PUBLISHED", "API 已下架，不能发布新版本。", request);
            case API_ARCHIVED -> archived(request);
            case DISABLED -> error(409, "API_REPUBLICATION_DISABLED", "当前尚未开放新版本发布。", request);
            case CONFLICT -> revisionConflict(request);
            case BASE_CONFLICT -> baseConflict(request);
            case VERSION_LIMIT -> error(409, "API_VERSION_LIMIT", "API 版本已达上限，无法继续发布。", request);
            case ROLLED_BACK -> error(503, "DRAFT_PUBLISH_FAILED", "本次未发布，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "DRAFT_PUBLISH_OUTCOME_UNKNOWN", "暂时无法确认此次发布，请按来源编号核对。", request);
        };
    }

    // 同一历史入口支持初始 V1 和永久工作来源，不依赖开关或上架状态。
    @GetMapping(API + "/publications/{sourceDraftId}")
    ResponseEntity<?> publication(@PathVariable String apiId, @PathVariable String sourceDraftId,
                                  HttpServletRequest request) throws IOException {
        emptyRead(request, apiId, sourceDraftId);
        try {
            var result = drafts.publication(UUID.fromString(apiId), UUID.fromString(sourceDraftId));
            if (result instanceof WorkingDraftService.FoundPublication found) return ResponseEntity.ok(found.version());
            return switch (((WorkingDraftService.PublicationMissing) result).failure()) {
                case API_NOT_FOUND -> apiMissing(request);
                case NOT_PUBLISHED -> error(404, "DRAFT_NOT_PUBLISHED", "本次尚未查到配置版本。", request);
                case SOURCE_NOT_FOUND, WORKING_NOT_FOUND -> error(404, "DRAFT_NOT_FOUND", "本次未查到此 API 的来源。", request);
            };
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return error(503, "DRAFT_PUBLICATION_READ_FAILED", "暂时无法读取配置版本，请重试。", request);
        }
    }

    // 公开边界错误只携带稳定代码和请求号，不暴露正文或异常细节。
    @ExceptionHandler(RequestRejected.class)
    ResponseEntity<?> rejected(RequestRejected failure, HttpServletRequest request) {
        return error(failure.status, failure.code, failure.getMessage(), request);
    }

    // 原始查询串非空或空串均拒绝，路径校验优先于媒体类型和正文读取。
    private static void paths(HttpServletRequest request, String... ids) {
        if (request.getQueryString() != null) throw invalid();
        for (String id : ids) if (!DraftValidation.isId(id)) throw invalid();
    }

    // 一个实际字节足以判定只读请求带正文，HEAD 自动沿用 GET 的无副作用路径。
    private static void emptyRead(HttpServletRequest request, String... ids) throws IOException {
        paths(request, ids);
        if (request.getInputStream().read() != -1) throw invalid();
    }

    // 严格 UTF-8 和 JSON 解析只读取有界实际字节，不信任 Content-Length。
    private static JsonNode body(HttpServletRequest request) throws IOException {
        if (!jsonMediaType(request.getContentType()))
            throw new RequestRejected(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误。");
        byte[] bytes = request.getInputStream().readNBytes(DraftValidation.MAX_BYTES + 1);
        if (bytes.length > DraftValidation.MAX_BYTES)
            throw new RequestRejected(413, "DRAFT_BODY_TOO_LARGE", "请求正文超出大小限制。");
        try {
            JsonNode parsed = DraftValidation.readBody(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString());
            if (parsed == null || !parsed.isObject()) throw invalid();
            return parsed;
        } catch (JacksonException | CharacterCodingException failure) {
            throw invalid();
        }
    }

    // 只接受 application/json 及省略或 UTF-8 字符集。
    private static boolean jsonMediaType(String value) {
        try {
            if (value == null) return false;
            MediaType type = MediaType.parseMediaType(value);
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                    && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
        } catch (InvalidMediaTypeException failure) {
            return false;
        }
    }

    // 活动和稳定详情共用已验证的只读结果映射。
    private static ResponseEntity<?> draftRead(WorkingDraftService.DraftRead result, HttpServletRequest request) {
        if (result instanceof WorkingDraftService.FoundDraft found) return ResponseEntity.ok(found.detail());
        return ((WorkingDraftService.DraftMissing) result).failure() == WorkingDraftService.ReadFailure.API_NOT_FOUND
                ? apiMissing(request) : sourceMissing(request);
    }

    // 路由位置始终使用实际返回的来源编号，合流失败者不占用请求编号。
    private static String location(String apiId, UUID sourceId) {
        return "/api/admin/apis/" + apiId + "/working-drafts/" + sourceId;
    }

    // 固定会话期限由身份过滤器提供，锁内再次验证。
    private static Instant expiry(HttpServletRequest request) {
        return (Instant) request.getAttribute("expiresAt");
    }

    // 日志只记录公开身份编号、路由模板与事务结束结果。
    private static void log(HttpServletRequest request, SessionPrincipal actor, String route, String apiId,
                            String draftId, String outcome, long started) {
        LOGGER.info("API_WORKING_DRAFT request_id={} route={} actor_id={} api_id={} draft_id={} outcome={} duration_ms={}",
                ErrorResponses.requestId(request), route, actor.getUserId(), apiId, draftId, outcome,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    // 字段错误使用四字段信封并保留稳定嵌套路径。
    private static ResponseEntity<?> validation(List<FieldError> errors, String message, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse(
                "VALIDATION_FAILED", message, ErrorResponses.requestId(request), errors));
    }

    // 缺失 API 的优先级高于来源缺失。
    private static ResponseEntity<?> apiMissing(HttpServletRequest request) {
        return error(404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。", request);
    }

    // 归档后所有新工作草稿写入共用同一冲突响应。
    private static ResponseEntity<?> archived(HttpServletRequest request) {
        return error(409, "API_ARCHIVED", "API 已归档。", request);
    }

    // 永久归属不匹配时统一表示此 API 下没有工作来源。
    private static ResponseEntity<?> sourceMissing(HttpServletRequest request) {
        return error(404, "WORKING_DRAFT_NOT_FOUND", "本次未查到此 API 的工作草稿。", request);
    }

    // 修订冲突提示重新读取，保存和新发布使用同一新契约消息。
    private static ResponseEntity<?> revisionConflict(HttpServletRequest request) {
        return error(409, "DRAFT_REVISION_CONFLICT", "草稿已被修改，请重新读取后再提交。", request);
    }

    // 过期建立或发布基准必须由客户端重新确认。
    private static ResponseEntity<?> baseConflict(HttpServletRequest request) {
        return error(409, "WORKING_DRAFT_BASE_CONFLICT", "API 当前版本已变化，请重新读取后确认。", request);
    }

    // 读取故障与资源不存在分开，损坏存储不能伪装成功或空槽。
    private static ResponseEntity<?> readFailed(HttpServletRequest request) {
        return error(503, "DRAFT_READ_FAILED", "暂时无法读取草稿，请重试。", request);
    }

    // 格式失败使用固定公开消息。
    private static RequestRejected invalid() {
        return new RequestRejected(400, "INVALID_REQUEST", "请求格式有误。");
    }

    // 普通错误沿用三字段响应信封。
    private static ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }

    private static final class RequestRejected extends RuntimeException {
        private final int status;
        private final String code;

        // 解析失败只携带允许公开的错误分类。
        private RequestRejected(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
