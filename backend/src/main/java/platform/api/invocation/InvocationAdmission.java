package platform.api.invocation;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import platform.api.ApiInputs;
import platform.api.ApiInputs.InvocationMethod;
import platform.api.PathTemplate;
import platform.api.UpstreamToken;
import platform.api.UpstreamTokenCodec;
import platform.api.UpstreamTokenCodec.VersionBinding;
import platform.api.key.ApiKeyVerifier;
import platform.api.key.KeyDigest;
import static platform.api.invocation.InvocationModels.*;

// 短受理事务复用管理锁，网络请求始终在事务结束之后执行。
@Service
class InvocationAdmission {
    private final JdbcTemplate jdbc;
    private final ApiKeyVerifier keys;
    private final UpstreamTokenCodec tokens;
    private final InvocationRecordService records;
    private final TransactionTemplate admission;
    private record RecordedRejection(InvocationProblem problem) { }

    // 受理具有独立名称、隔离级别和五秒数据库时限。
    InvocationAdmission(JdbcTemplate jdbc, ApiKeyVerifier keys, UpstreamTokenCodec tokens,
                        InvocationRecordService records, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.tokens = tokens;
        this.records = records;
        admission = new TransactionTemplate(manager);
        admission.setName("invocation-admit");
        admission.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        admission.setTimeout(5);
    }

    // 拒绝也先正常结束事务；提交异常优先于所有预备结果。
    AdmittedCall admit(KeyDigest digest, UUID apiId, InvocationPayload payload, RecordStart start) {
        Object result;
        try {
            result = admission.execute(status -> {
                jdbc.queryForList("SELECT pg_advisory_xact_lock(348345, 1)");
                var owner = keys.findActiveOwner(digest);
                if (owner.isEmpty()) return new InvocationProblem(401, "API_KEY_INVALID");
                var versions = jdbc.query("""
                        SELECT a.api_id, v.version_number, v.method, v.upstream_base_url, v.upstream_path,
                               v.input_fields_json, v.upstream_auth, v.upstream_token_ciphertext, v.timeout_seconds, v.timeout_defaulted
                        FROM platform_api a JOIN api_config_version v
                          ON v.api_id=a.api_id AND v.version_number=a.current_version_number
                        WHERE a.api_id = ? AND a.status='PUBLISHED'
                        """, (row, index) -> published(row), apiId);
                if (versions.isEmpty()) return new InvocationProblem(404, "INVOCATION_API_NOT_FOUND");
                var version = versions.getFirst();
                var key = owner.get();
                records.start(start, key.ownerId(), apiId, version.versionNumber());
                if (version.method() != payload.method())
                    return new RecordedRejection(InvocationProblem.methodNotAllowed(version.method()));
                try {
                    return new AdmittedCall(key.keyId(), key.ownerId(), version,
                            InvocationInput.validateAndEncode(version, payload), payload.body());
                } catch (InvocationProblem rejected) { return new RecordedRejection(rejected); }
            });
        } catch (RuntimeException failure) { throw new InvocationProblem(503, "INVOCATION_READ_FAILED"); }
        if (result instanceof InvocationProblem rejected) throw rejected;
        if (result instanceof RecordedRejection rejected) {
            records.finish(start.id(), start.platformResult(rejected.problem(), false));
            throw rejected.problem();
        }
        if (!(result instanceof AdmittedCall call)) throw new InvocationProblem(503, "INVOCATION_READ_FAILED");
        return call;
    }

    // 快照完整验证后才构造受理使用的配置，不补存储默认值。
    private PublishedInvocation published(ResultSet row) throws SQLException {
        try {
            var method = InvocationMethod.valueOf(row.getString("method"));
            int timeout = row.getInt("timeout_seconds");
            if (row.wasNull() || timeout < 1 || timeout > 120 || row.getBoolean("timeout_defaulted") && timeout != 30)
                throw new IllegalArgumentException("Invalid timeout");
            URI origin = new URI(row.getString("upstream_base_url")).parseServerAuthority();
            var template = PathTemplate.parse(row.getString("upstream_path"));
            if (!("http".equalsIgnoreCase(origin.getScheme()) || "https".equalsIgnoreCase(origin.getScheme()))
                    || origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null || !(origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))
                    || origin.getRawAuthority().endsWith(":") || origin.getPort() != -1 && (origin.getPort() < 1 || origin.getPort() > 65535))
                throw new IllegalArgumentException("Invalid target");
            var stored = InvocationJson.MAPPER.readTree(row.getString("input_fields_json"));
            var fields = ApiInputs.read(method, stored);
            UUID apiId = row.getObject("api_id", UUID.class);
            int version = row.getInt("version_number");
            if (apiId == null || apiId.version() != 4 || apiId.variant() != 2 || version < 1)
                throw new IllegalArgumentException("Invalid version");
            String auth = row.getString("upstream_auth");
            byte[] ciphertext = row.getBytes("upstream_token_ciphertext");
            Optional<UpstreamToken> token;
            if ("NONE".equals(auth) && ciphertext == null) token = Optional.empty();
            else if ("BEARER".equals(auth) && "https".equalsIgnoreCase(origin.getScheme()))
                token = Optional.of(tokens.open(new VersionBinding(apiId, version), ciphertext));
            else throw new IllegalArgumentException("Invalid invocation authentication");
            return new PublishedInvocation(apiId, version, method, origin, template, fields, timeout, token);
        } catch (RuntimeException | URISyntaxException failure) { throw new IllegalArgumentException("Invalid invocation snapshot"); }
    }
}
