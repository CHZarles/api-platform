package platform.identity.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

// API 路由错误直接返回公共信封，避免容器 /error 再次触发会话认证。
@RestControllerAdvice
class HttpRoutingErrors {
    // 只从 MVC 已注册的方法生成 Allow，并保留隐式 HEAD 和 OPTIONS 能力。
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<?> methodNotAllowed(HttpRequestMethodNotSupportedException failure, HttpServletRequest request)
            throws HttpRequestMethodNotSupportedException {
        if (!request.getServletPath().startsWith("/api/")) throw failure;
        var methods = new LinkedHashSet<HttpMethod>();
        if (failure.getSupportedHttpMethods() != null) methods.addAll(failure.getSupportedHttpMethods());
        if (methods.contains(HttpMethod.GET)) methods.add(HttpMethod.HEAD);
        methods.add(HttpMethod.OPTIONS);
        return ResponseEntity.status(405).allow(methods.toArray(HttpMethod[]::new))
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponses.ErrorResponse("METHOD_NOT_ALLOWED", "此接口不支持该请求方法。",
                        ErrorResponses.requestId(request)));
    }

    // 未注册 API 路径与已注册路径的方法错误分开，静态文档沿用原处理。
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<?> notFound(NoResourceFoundException failure, HttpServletRequest request) throws NoResourceFoundException {
        if (!request.getServletPath().startsWith("/api/")) throw failure;
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponses.ErrorResponse("ENDPOINT_NOT_FOUND", "未找到此接口。",
                        ErrorResponses.requestId(request)));
    }

    // JSON API 的协商失败使用固定错误正文，不二次协商或跳转到认证入口。
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<?> notAcceptable(HttpMediaTypeNotAcceptableException failure, HttpServletRequest request)
            throws HttpMediaTypeNotAcceptableException {
        if (!request.getServletPath().startsWith("/api/")) throw failure;
        return ResponseEntity.status(406).contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponses.ErrorResponse("NOT_ACCEPTABLE", "此接口无法提供所请求的响应类型。",
                        ErrorResponses.requestId(request)));
    }
}
