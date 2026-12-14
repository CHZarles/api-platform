package platform.api.invocation;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import platform.api.key.ApiKeyVerifier;
import platform.api.key.KeyDigest;
import static platform.api.invocation.InvocationModels.*;

// 短受理事务复用管理锁，网络请求始终在事务结束之后执行。
@Service
class InvocationAdmission {
    private final JdbcTemplate jdbc;
    private final ApiKeyVerifier keys;
    private final TransactionTemplate admission;

    // 受理具有独立名称、隔离级别和五秒数据库时限。
    InvocationAdmission(JdbcTemplate jdbc, ApiKeyVerifier keys, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.keys = keys;
        admission = new TransactionTemplate(manager);
        admission.setName("invocation-admit");
        admission.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        admission.setTimeout(5);
    }

    // 拒绝也先正常结束事务；提交异常优先于所有预备结果。
    AdmittedCall admit(KeyDigest digest, UUID apiId, InvocationPayload payload) {
        Object result;
        try {
            result = admission.execute(status -> {
                jdbc.queryForList("SELECT pg_advisory_xact_lock(348345, 1)");
                var owner = keys.findActiveOwner(digest);
                if (owner.isEmpty()) return new InvocationProblem(401, "API_KEY_INVALID");
                var versions = jdbc.query("""
                        SELECT a.api_id, v.version_number, v.method, v.upstream_base_url, v.upstream_path,
                               v.input_fields_json, v.upstream_auth, v.timeout_seconds
                        FROM platform_api a JOIN api_config_version v
                          ON v.api_id=a.api_id AND v.version_number=a.current_version_number
                        WHERE a.api_id = ? AND a.status='PUBLISHED'
                        """, (row, index) -> published(row), apiId);
                if (versions.isEmpty()) return new InvocationProblem(404, "INVOCATION_API_NOT_FOUND");
                var version = versions.getFirst();
                if (version.method() != payload.method()) return InvocationProblem.methodNotAllowed(version.method());
                try {
                    var key = owner.get();
                    return switch (payload) {
                        case GetQuery query -> new AdmittedCall(key.keyId(), key.ownerId(), version,
                                InvocationInput.validateAndEncode(version, query.values()), Optional.empty());
                        case PostJson body -> {
                            InvocationInput.validatePost(version, body);
                            yield new AdmittedCall(key.keyId(), key.ownerId(), version, version.target(), Optional.of(body));
                        }
                    };
                } catch (InvocationProblem rejected) { return rejected; }
            });
        } catch (RuntimeException failure) { throw new InvocationProblem(503, "INVOCATION_READ_FAILED"); }
        if (result instanceof InvocationProblem rejected) throw rejected;
        if (!(result instanceof AdmittedCall call)) throw new InvocationProblem(503, "INVOCATION_READ_FAILED");
        return call;
    }

    // 快照完整验证后才构造受理使用的配置，不补存储默认值。
    private PublishedInvocation published(ResultSet row) throws SQLException {
        try {
            var method = InvocationMethod.valueOf(row.getString("method"));
            String location = switch (method) { case GET -> "QUERY"; case POST -> "BODY"; };
            if (!"NONE".equals(row.getString("upstream_auth")))
                throw new IllegalArgumentException("Invalid invocation snapshot");
            int timeout = row.getInt("timeout_seconds");
            if (row.wasNull() || timeout < 1 || timeout > 120) throw new IllegalArgumentException("Invalid timeout");
            URI origin = new URI(row.getString("upstream_base_url")).parseServerAuthority();
            String path = row.getString("upstream_path");
            URI fixedPath = new URI(path);
            if (!("http".equalsIgnoreCase(origin.getScheme()) || "https".equalsIgnoreCase(origin.getScheme()))
                    || origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null || !(origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))
                    || origin.getRawAuthority().endsWith(":") || origin.getPort() != -1 && (origin.getPort() < 1 || origin.getPort() > 65535)
                    || !path.startsWith("/") || path.startsWith("//") || fixedPath.getRawAuthority() != null
                    || fixedPath.getRawQuery() != null || fixedPath.getRawFragment() != null)
                throw new IllegalArgumentException("Invalid target");
            var stored = InvocationJson.MAPPER.readTree(row.getString("input_fields_json"));
            if (stored == null || !stored.isArray() || stored.size() > 100) throw new IllegalArgumentException("Invalid fields");
            var fields = new ArrayList<InputField>();
            var names = new HashSet<String>();
            for (var field : stored) {
                if (!field.isObject() || field.size() != 4 || !field.path("location").isString()
                        || !location.equals(field.path("location").asText()) || !field.path("name").isString()
                        || !field.path("type").isString() || !field.path("required").isBoolean())
                    throw new IllegalArgumentException("Invalid field");
                String name = field.path("name").asText();
                if (name.matches("\\p{IsWhite_Space}*") || name.codePointCount(0, name.length()) > 128
                        || name.indexOf(0) >= 0 || !names.add(name)) throw new IllegalArgumentException("Invalid field name");
                fields.add(new InputField(name, InputType.valueOf(field.path("type").asText()), field.path("required").booleanValue()));
            }
            UUID apiId = row.getObject("api_id", UUID.class);
            int version = row.getInt("version_number");
            if (apiId == null || apiId.version() != 4 || apiId.variant() != 2 || version < 1)
                throw new IllegalArgumentException("Invalid version");
            return new PublishedInvocation(apiId, version, method,
                    URI.create(origin.getScheme() + "://" + origin.getRawAuthority() + fixedPath.getRawPath()), fields, timeout);
        } catch (RuntimeException | URISyntaxException failure) { throw new IllegalArgumentException("Invalid invocation snapshot"); }
    }
}
