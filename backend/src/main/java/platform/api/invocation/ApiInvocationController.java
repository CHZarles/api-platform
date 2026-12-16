package platform.api.invocation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import platform.api.ApiInputs.InvocationMethod;
import platform.api.key.KeyDigest;
import platform.identity.auth.web.ErrorResponses;
import tools.jackson.databind.ObjectMapper;
import static platform.api.invocation.InvocationModels.*;

// HTTP 边界完成输入检查后受理，再返回完整校验的上游字节。
@RestController
class ApiInvocationController {
    private static final Pattern PATH = Pattern.compile("/api/invoke/([0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})(?:/(.*))?");
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiInvocationController.class);
    private final InvocationAdmission admission;
    private final UpstreamClient upstream;
    private final InvocationRecordService records;
    private final Clock clock;
    private final ObjectMapper mapper;

    // 控制器持有调用计时，网络执行只接收受理快照。
    ApiInvocationController(InvocationAdmission admission, UpstreamClient upstream, InvocationRecordService records,
                            Clock clock, ObjectMapper mapper) {
        this.admission = admission;
        this.upstream = upstream;
        this.records = records;
        this.clock = clock;
        this.mapper = mapper;
    }

    // 同一后备映射覆盖不规范子路径，防止错误分派回网页认证。
    @RequestMapping({"/api/invoke", "/api/invoke/**"})
    void invoke(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var start = new RecordStart(UUID.fromString(ErrorResponses.requestId(request)),
                clock.instant().truncatedTo(ChronoUnit.MICROS), System.nanoTime());
        request.setAttribute("invocationStarted", start);
        var path = PATH.matcher(request.getRequestURI().substring(request.getContextPath().length()));
        if (!path.matches()) throw InvocationProblem.invalidRequest();
        requireJsonAccept(request);
        var named = InvocationInput.decodePath(path.group(2));
        InvocationPayload payload;
        var method = (InvocationMethod) request.getAttribute(ApiKeyHeaderFilter.METHOD_ATTRIBUTE);
        if (!method.hasJsonBody()) {
            payload = new InvocationPayload(method, named, InvocationInput.decode(request.getQueryString()), Optional.empty());
            if (request.getInputStream().read() != -1) throw InvocationProblem.invalidRequest();
        } else {
            if (request.getQueryString() != null && !request.getQueryString().isEmpty()) throw InvocationProblem.invalidRequest();
            requireBodyMedia(request);
            var body = InvocationJson.readBody(method, request.getInputStream().readNBytes(InvocationJson.MAX_BODY_BYTES + 1));
            payload = new InvocationPayload(method, named, Map.of(), Optional.of(body));
        }
        var call = admission.admit((KeyDigest) request.getAttribute(ApiKeyHeaderFilter.DIGEST_ATTRIBUTE),
                UUID.fromString(path.group(1)), payload, start);
        response.setHeader("X-API-ID", call.published().apiId().toString());
        response.setHeader("X-API-Version", Integer.toString(call.published().versionNumber()));
        UpstreamResponse result;
        try {
            result = upstream.execute(call);
        } catch (RuntimeException failure) {
            var problem = failure instanceof InvocationProblem known ? known : new InvocationProblem(500, "INVOCATION_FAILED");
            records.finish(start.id(), start.platformResult(problem, true));
            throw problem;
        }
        records.finish(start.id(), start.upstreamResult(result.status()));
        response.setStatus(result.status());
        response.setHeader("X-API-Response-Source", "upstream");
        if (result.status() != 204) {
            response.setContentType("application/json");
            response.getOutputStream().write(result.body());
        }
        log(request, response, "UPSTREAM_RESPONSE");
    }

    // 只接收单个具体 JSON 媒体类型和未压缩的 UTF-8 正文。
    private static void requireBodyMedia(HttpServletRequest request) {
        var types = Collections.list(request.getHeaders("Content-Type"));
        var encodings = Collections.list(request.getHeaders("Content-Encoding"));
        try {
            if (types.size() == 1 && (encodings.isEmpty()
                    || encodings.size() == 1 && encodings.getFirst().trim().equalsIgnoreCase("identity"))) {
                var media = MediaType.parseMediaType(types.getFirst());
                String subtype = media.getSubtype().toLowerCase(Locale.ROOT);
                if (media.getType().equalsIgnoreCase("application") && !subtype.contains("*")
                        && (subtype.equals("json") || subtype.length() > 5 && subtype.endsWith("+json"))
                        && (media.getCharset() == null || media.getCharset().equals(StandardCharsets.UTF_8))) return;
            }
        } catch (IllegalArgumentException failure) { }
        throw new InvocationProblem(415, "INVOCATION_UNSUPPORTED_MEDIA_TYPE");
    }

    // 显式协商在上游请求前完成，精确拒绝优先于通配符。
    private static void requireJsonAccept(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders("Accept"));
        if (headers.isEmpty()) return;
        try {
            int specificity = -1;
            double quality = 0;
            for (var media : MediaType.parseMediaTypes(String.join(",", headers))) {
                if (!media.includes(MediaType.APPLICATION_JSON)) continue;
                int current = media.isWildcardType() ? 0 : media.isWildcardSubtype() ? 1 : 2;
                if (current > specificity) { specificity = current; quality = media.getQualityValue(); }
                else if (current == specificity) quality = Math.max(quality, media.getQualityValue());
            }
            if (quality > 0) return;
        } catch (IllegalArgumentException failure) { }
        throw new InvocationProblem(406, "INVOCATION_NOT_ACCEPTABLE");
    }

    // 调用范围的故障始终使用固定平台错误，保留受理后版本头。
    @ExceptionHandler(Exception.class)
    void failure(Exception failure, HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (response.isCommitted()) return;
        var problem = failure instanceof InvocationProblem known ? known : new InvocationProblem(500, "INVOCATION_FAILED");
        problem.write(mapper, request, response);
        log(request, response, problem.code);
    }

    // 日志仅使用固定路由、生成编号和结果类别，不记录原始 URL 或异常文本。
    private static void log(HttpServletRequest request, HttpServletResponse response, String outcome) {
        Object started = request.getAttribute("invocationStarted");
        long duration = started instanceof RecordStart start ? start.elapsedMillis() : 0;
        LOGGER.info("API_INVOCATION request_id={} route=/api/invoke/{apiId} outcome={} status={} duration_ms={}",
                ErrorResponses.requestId(request), outcome, response.getStatus(), duration);
    }
}
