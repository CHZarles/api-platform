package platform.api.catalog;

import jakarta.persistence.PersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import platform.identity.auth.web.ErrorResponses;

@RestController
public class ApiCatalogController {
    private static final String PATH = "/api/catalog";
    private final ApiCatalogService catalog;

    // 控制器只处理目录读取的 HTTP 边界。
    ApiCatalogController(ApiCatalogService catalog) {
        this.catalog = catalog;
    }

    // 列表仅允许一个规范的 after 游标，身份限制由既有过滤器执行。
    @GetMapping(PATH)
    ResponseEntity<?> list(HttpServletRequest request) {
        var params = request.getParameterMap();
        if (params.size() > 1 || !params.isEmpty() && (!params.containsKey("after")
                || params.get("after").length != 1 || !isId(params.get("after")[0]))) return invalid(request);
        try {
            return ResponseEntity.ok(catalog.list(params.isEmpty() ? null : UUID.fromString(params.get("after")[0])));
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 详情只接受平台编号，未找到与读取失败分别返回。
    @GetMapping(PATH + "/{apiId}")
    ResponseEntity<?> detail(@PathVariable String apiId, HttpServletRequest request) {
        if (!isId(apiId) || !request.getParameterMap().isEmpty()) return invalid(request);
        try {
            var detail = catalog.find(UUID.fromString(apiId));
            return detail.isPresent() ? ResponseEntity.ok(detail.get())
                    : error(404, "CATALOG_API_NOT_FOUND", "本次未查到此 API。", request);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return readFailed(request);
        }
    }

    // 仅接受小写规范 UUID v4，避免 Java 宽松解析接受其他形态。
    private static boolean isId(String value) {
        return value != null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    // 参数错误不回显原始地址内容。
    private static ResponseEntity<?> invalid(HttpServletRequest request) {
        return error(400, "INVALID_REQUEST", "请求格式有误。", request);
    }

    // 存储和事务故障不能伪装成空目录或未找到。
    private static ResponseEntity<?> readFailed(HttpServletRequest request) {
        return error(503, "CATALOG_READ_FAILED", "暂时无法读取 API 目录，请重试。", request);
    }

    // 沿用公共错误结构及请求编号。
    private static ResponseEntity<?> error(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorResponses.ErrorResponse(code, message, ErrorResponses.requestId(request)));
    }
}
