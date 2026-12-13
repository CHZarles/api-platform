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
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.SessionPrincipal;
import platform.identity.auth.web.ErrorResponses;
import platform.api.draft.ApiDraftService.LifecycleCommand;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
public class ApiDraftController {
    private static final String PATH = "/api/admin/api-drafts";
    private static final String API_STATE = "/api/admin/apis/{id}";
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiDraftController.class);
    private final ApiDraftService drafts;

    // 控制器负责 HTTP，事务提交确认由服务负责。
    ApiDraftController(ApiDraftService drafts) {
        this.drafts = drafts;
    }

    // 状态查询和命令按平台 API 编号定位，不将草稿编号当作 API。
    @GetMapping(API_STATE)
    ResponseEntity<?> apiState(@PathVariable String id, HttpServletRequest request,
                               @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (!validStateRequest(id, request)) return invalid(request);
        long started = System.nanoTime();
        try {
            var state = drafts.findApiState(UUID.fromString(id));
            logApiState(request, actor, id, API_STATE, state.isPresent() ? "READ" : "NOT_FOUND", started);
            return state.<ResponseEntity<?>>map(ResponseEntity::ok)
                    .orElseGet(() -> error(404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。", request));
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            logApiState(request, actor, id, API_STATE, "READ_FAILED", started);
            return error(503, "ADMIN_API_READ_FAILED", "暂时无法读取 API 状态，请重试。", request);
        }
    }

    // 下架先由事务服务复核权限并确认结束，再返回持久化状态。
    @PostMapping(API_STATE + "/unpublish")
    ResponseEntity<?> unpublish(@PathVariable String id, HttpServletRequest request,
                                @AuthenticationPrincipal SessionPrincipal actor)
            throws IOException {
        return changeLifecycle(id, request, actor, LifecycleCommand.UNPUBLISH);
    }

    // 归档仅接受已下架的 API，并在事务确认结束后返回最终状态。
    @PostMapping(API_STATE + "/archive")
    ResponseEntity<?> archive(@PathVariable String id, HttpServletRequest request,
                              @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        return changeLifecycle(id, request, actor, LifecycleCommand.ARCHIVE);
    }

    // 两种状态命令共用请求检查和日志，各自保留独立的失败与未知结果错误码。
    private ResponseEntity<?> changeLifecycle(String id, HttpServletRequest request, SessionPrincipal actor,
                                              LifecycleCommand command) throws IOException {
        if (!validStateRequest(id, request)) return invalid(request);
        long started = System.nanoTime();
        var result = drafts.changeLifecycle(actor, (Instant) request.getAttribute("expiresAt"), UUID.fromString(id), command);
        boolean archive = command == LifecycleCommand.ARCHIVE;
        String route = API_STATE + (archive ? "/archive" : "/unpublish");
        if (result instanceof ApiDraftService.LifecycleCompleted completed) {
            logApiState(request, actor, id, route, completed.state().status().name(), started);
            return ResponseEntity.ok(completed.state());
        }
        var failure = ((ApiDraftService.LifecycleRejected) result).failure();
        logApiState(request, actor, id, route, failure.name(), started);
        return switch (failure) {
            case NOT_FOUND -> error(404, "ADMIN_API_NOT_FOUND", "本次未查到此 API。", request);
            case NOT_UNPUBLISHED -> error(409, "API_NOT_UNPUBLISHED", "请先下架 API。", request);
            case ARCHIVED -> error(409, "API_ARCHIVED", "API 已归档。", request);
            case ROLLED_BACK -> archive ? error(503, "API_ARCHIVE_FAILED", "本次未完成归档，请稍后核对。", request)
                    : error(503, "API_UNPUBLISH_FAILED", "本次未完成下架，请稍后核对。", request);
            case OUTCOME_UNKNOWN -> archive ? error(503, "API_ARCHIVE_OUTCOME_UNKNOWN", "暂时无法确认归档结果，请读取管理状态核对。", request)
                    : error(503, "API_UNPUBLISH_OUTCOME_UNKNOWN", "暂时无法确认下架结果，请读取管理状态核对。", request);
        };
    }

    // 结果在事务结束后记录，仅包含路由模板、身份编号、请求号与耗时。
    private static void logApiState(HttpServletRequest request, SessionPrincipal actor, String id,
                                    String route, String outcome, long started) {
        LOGGER.info("API_STATE request_id={} route={} actor_id={} api_id={} outcome={} duration_ms={}",
                ErrorResponses.requestId(request), route, actor.getUserId(), id, outcome,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    // 一个字节足以区分空正文与非法正文，避免读取任意大请求体。
    private static boolean validStateRequest(String id, HttpServletRequest request) throws IOException {
        return DraftValidation.isId(id) && request.getQueryString() == null && request.getInputStream().read() == -1;
    }

    // 创建前完成媒体类型、实际字节数及全部字段校验。
    @PostMapping(PATH)
    ResponseEntity<?> create(HttpServletRequest request, @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (!request.getParameterMap().isEmpty()) return invalid(request);
        if (!isJson(request.getContentType())) return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误。", request);
        byte[] bytes = request.getInputStream().readNBytes(DraftValidation.MAX_BYTES + 1);
        if (bytes.length > DraftValidation.MAX_BYTES) return error(413, "DRAFT_BODY_TOO_LARGE", "请求正文超出大小限制。", request);
        JsonNode body;
        try {
            String source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            body = DraftValidation.readBody(source);
        } catch (JacksonException | CharacterCodingException failure) {
            return invalid(request);
        }
        if (body == null || !body.isObject()) return invalid(request);
        var errors = new ArrayList<ErrorResponses.FieldError>();
        var command = DraftValidation.validateCreate(body, errors);
        if (!errors.isEmpty()) return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse(
                "VALIDATION_FAILED", "请检查草稿字段。", ErrorResponses.requestId(request), errors));
        long started = System.nanoTime();
        var result = drafts.create(actor, (Instant) request.getAttribute("expiresAt"), command);
        String outcome = result.detail() != null ? "CREATED" : result.failure().name();
        LOGGER.info("API_DRAFT_{} request_id={} route={} actor_id={} draft_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), PATH, actor.getUserId(), command.id(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (result.detail() != null) return ResponseEntity.status(201).header("Location", PATH + "/" + command.id()).body(result.detail());
        return switch (result.failure()) {
            case ID_EXISTS -> error(409, "DRAFT_ID_EXISTS", "编号已存在，本次未新建。", request);
            case ROLLED_BACK -> error(503, "DRAFT_CREATE_FAILED", "本次草稿未保存，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "DRAFT_CREATE_OUTCOME_UNKNOWN", "暂时无法确认此次保存，请按编号核对。", request);
        };
    }

    // 修改只接受原编号和完整配置，沿用创建的严格 HTTP 边界。
    @PutMapping(PATH + "/{id}")
    ResponseEntity<?> update(@PathVariable String id, HttpServletRequest request,
                             @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (!DraftValidation.isId(id) || !request.getParameterMap().isEmpty()) return invalid(request);
        if (!isJson(request.getContentType())) return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误。", request);
        byte[] bytes = request.getInputStream().readNBytes(DraftValidation.MAX_BYTES + 1);
        if (bytes.length > DraftValidation.MAX_BYTES) return error(413, "DRAFT_BODY_TOO_LARGE", "请求正文超出大小限制。", request);
        JsonNode body;
        try {
            body = DraftValidation.readBody(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());
        } catch (JacksonException | CharacterCodingException failure) {
            return invalid(request);
        }
        if (body == null || !body.isObject()) return invalid(request);
        var errors = new ArrayList<ErrorResponses.FieldError>();
        var command = DraftValidation.validateUpdate(body, errors);
        if (!errors.isEmpty()) return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse(
                "VALIDATION_FAILED", "请检查草稿字段。", ErrorResponses.requestId(request), errors));
        long started = System.nanoTime();
        var result = drafts.update(actor, (Instant) request.getAttribute("expiresAt"), UUID.fromString(id), command);
        String outcome = result instanceof ApiDraftService.Updated ? "UPDATED" : ((ApiDraftService.UpdateRejected) result).failure().name();
        LOGGER.info("API_DRAFT_{} request_id={} route={} actor_id={} draft_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), PATH, actor.getUserId(), id,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (result instanceof ApiDraftService.Updated updated) return ResponseEntity.ok(updated.detail());
        return switch (((ApiDraftService.UpdateRejected) result).failure()) {
            case NOT_FOUND -> error(404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。", request);
            case ALREADY_PUBLISHED -> error(409, "DRAFT_ALREADY_PUBLISHED", "此来源已形成配置版本，无法继续修改。", request);
            case CONFLICT -> error(409, "DRAFT_REVISION_CONFLICT", "草稿已被修改，请重新读取后再保存。", request);
            case REVISION_LIMIT -> error(409, "DRAFT_REVISION_LIMIT", "草稿修订已达上限，无法继续修改。", request);
            case ROLLED_BACK -> error(503, "DRAFT_UPDATE_FAILED", "本次修改未保存，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "DRAFT_UPDATE_OUTCOME_UNKNOWN", "暂时无法确认此次修改，请按编号核对当前内容。", request);
        };
    }

    // 发布命令沿用草稿写入边界，保存内容的发布门槛在事务内检查。
    @PostMapping(PATH + "/{id}/publication")
    ResponseEntity<?> publish(@PathVariable String id, HttpServletRequest request,
                              @AuthenticationPrincipal SessionPrincipal actor) throws IOException {
        if (!DraftValidation.isId(id) || !request.getParameterMap().isEmpty()) return invalid(request);
        if (!isJson(request.getContentType())) return error(415, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型有误。", request);
        byte[] bytes = request.getInputStream().readNBytes(DraftValidation.MAX_BYTES + 1);
        if (bytes.length > DraftValidation.MAX_BYTES) return error(413, "DRAFT_BODY_TOO_LARGE", "请求正文超出大小限制。", request);
        JsonNode body;
        try {
            body = DraftValidation.readBody(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());
        } catch (JacksonException | CharacterCodingException failure) {
            return invalid(request);
        }
        if (body == null || !body.isObject()) return invalid(request);
        var errors = new ArrayList<ErrorResponses.FieldError>();
        var command = DraftValidation.validatePublish(body, errors);
        if (!errors.isEmpty()) return ResponseEntity.badRequest().body(new ErrorResponses.ValidationErrorResponse(
                "VALIDATION_FAILED", "请检查发布命令。", ErrorResponses.requestId(request), errors));
        long started = System.nanoTime();
        var result = drafts.publish(actor, (Instant) request.getAttribute("expiresAt"), UUID.fromString(id), command);
        String outcome = result instanceof ApiDraftService.Published ? "PUBLISHED" : result instanceof ApiDraftService.InvalidContent
                ? "NOT_PUBLISHABLE" : ((ApiDraftService.PublishRejected) result).failure().name();
        LOGGER.info("API_DRAFT_PUBLISH_{} request_id={} route={} actor_id={} draft_id={} duration_ms={}", outcome,
                ErrorResponses.requestId(request), PATH + "/{id}/publication", actor.getUserId(), id,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (result instanceof ApiDraftService.Published published) return ResponseEntity.ok(published.version());
        if (result instanceof ApiDraftService.InvalidContent rejected) return ResponseEntity.unprocessableContent().body(
                new ErrorResponses.ValidationErrorResponse("DRAFT_NOT_PUBLISHABLE", "请补齐草稿并保存后再发布。",
                        ErrorResponses.requestId(request), rejected.errors()));
        return switch (((ApiDraftService.PublishRejected) result).failure()) {
            case NOT_FOUND -> error(404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。", request);
            case CONFLICT -> error(409, "DRAFT_REVISION_CONFLICT", "草稿已修改，请重新查看已保存内容后再发布。", request);
            case ROLLED_BACK -> error(503, "DRAFT_PUBLISH_FAILED", "本次未发布，请稍后重试。", request);
            case OUTCOME_UNKNOWN -> error(503, "DRAFT_PUBLISH_OUTCOME_UNKNOWN", "暂时无法确认此次发布，请按来源编号核对。", request);
        };
    }

    // 发布结果只读主库快照，不触发发布或上游访问。
    @GetMapping(PATH + "/{id}/publication")
    ResponseEntity<?> publication(@PathVariable String id, HttpServletRequest request) {
        if (!DraftValidation.isId(id) || !request.getParameterMap().isEmpty()) return invalid(request);
        try {
            var result = drafts.findPublication(UUID.fromString(id));
            if (!result.sourceExists()) return error(404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。", request);
            return result.version() == null ? error(404, "DRAFT_NOT_PUBLISHED", "本次尚未查到配置版本。", request)
                    : ResponseEntity.ok(result.version());
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return error(503, "DRAFT_PUBLICATION_READ_FAILED", "暂时无法读取配置版本，请重试。", request);
        }
    }

    // 编辑读取单独携带修订，旧详情和创建回执保持原契约。
    @GetMapping(PATH + "/{id}/edit")
    ResponseEntity<?> editable(@PathVariable String id, HttpServletRequest request) {
        if (!DraftValidation.isId(id) || !request.getParameterMap().isEmpty()) return invalid(request);
        try {
            var detail = drafts.findEditable(UUID.fromString(id));
            return detail == null ? error(404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。", request) : ResponseEntity.ok(detail);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 读取采用 UUID 游标，只允许一个有效 after 参数。
    @GetMapping(PATH)
    ResponseEntity<?> list(HttpServletRequest request) {
        var params = request.getParameterMap();
        if (params.size() > 1 || !params.isEmpty() && (!params.containsKey("after")
                || params.get("after").length != 1 || !DraftValidation.isId(params.get("after")[0]))) return invalid(request);
        try {
            return ResponseEntity.ok(drafts.list(params.isEmpty() ? null : UUID.fromString(params.get("after")[0])));
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 详情按独立编号查询，未找到与读取故障分别返回。
    @GetMapping(PATH + "/{id}")
    ResponseEntity<?> detail(@PathVariable String id, HttpServletRequest request) {
        if (!DraftValidation.isId(id) || !request.getParameterMap().isEmpty()) return invalid(request);
        try {
            var detail = drafts.find(UUID.fromString(id));
            return detail == null ? error(404, "DRAFT_NOT_FOUND", "本次未查到此编号的草稿。", request) : ResponseEntity.ok(detail);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 只接受 JSON 和 UTF-8 字符集。
    private static boolean isJson(String value) {
        try {
            if (value == null) return false;
            MediaType type = MediaType.parseMediaType(value);
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                    && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
        } catch (InvalidMediaTypeException failure) {
            return false;
        }
    }

    // 公开格式错误不暴露解析异常和正文。
    private static ResponseEntity<?> invalid(HttpServletRequest request) {
        return error(400, "INVALID_REQUEST", "请求格式有误。", request);
    }

    // 读取失败不能转为空列表或不存在。
    private static ResponseEntity<?> readFailed(HttpServletRequest request) {
        return error(503, "DRAFT_READ_FAILED", "暂时无法读取草稿，请重试。", request);
    }

    // 沿用统一错误结构与本次请求编号。
    private static ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }
}
