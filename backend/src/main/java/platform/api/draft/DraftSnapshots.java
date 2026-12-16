package platform.api.draft;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static platform.api.draft.DraftModels.*;

final class DraftSnapshots {
    record StoredContent(String name, String description, String method, String upstreamBaseUrl, String upstreamPath,
                         String inputFieldsJson, String upstreamAuth, byte[] ciphertext, Integer timeoutSeconds,
                         String requestExample, String responseExample) {
        // 快照独立持有密文，不共享 JDBC 驱动的可变数组。
        StoredContent {
            ciphertext = ciphertext == null ? null : ciphertext.clone();
        }
        // 返回副本，防止处理凭据时修改快照。
        @Override public byte[] ciphertext() { return ciphertext == null ? null : ciphertext.clone(); }
        // 存储快照不参与诊断输出。
        @Override public String toString() { return "StoredContent[REDACTED]"; }
    }
    record StoredVersion(UUID apiId, int versionNumber, UUID sourceDraftId, long sourceRevision,
                         StoredContent configuration, boolean timeoutDefaulted) { }

    // 原始配置和发布快照共享存储解码，不共用可变状态。
    private DraftSnapshots() { }

    // 已发布字段按显式前缀读取，避免联表时混入原始草稿列。
    static PublishedVersion version(ResultSet row, String prefix, ObjectMapper mapper) throws SQLException {
        return version(storedVersion(row, prefix), mapper);
    }

    // 先保留存储事实，调用方确认归属及命令优先级后才解码配置。
    static StoredVersion storedVersion(ResultSet row, String prefix) throws SQLException {
        return new StoredVersion(row.getObject(prefix + "api_id", UUID.class), row.getInt(prefix + "version_number"),
                row.getObject(prefix + "source_draft_id", UUID.class), row.getLong(prefix + "source_revision"),
                storedContent(row, prefix), row.getBoolean(prefix + "timeout_defaulted"));
    }

    // 发布配置解码失败仍是读取故障，不改变已存在的发布事实。
    static PublishedVersion version(StoredVersion stored, ObjectMapper mapper) {
        try {
            StoredContent raw = stored.configuration();
            var errors = new ArrayList<FieldError>();
            PublishableContent validated = DraftValidation.forPublication(content(raw, mapper), errors);
            if (!errors.isEmpty() || raw.timeoutSeconds() == null
                    || stored.timeoutDefaulted() && raw.timeoutSeconds() != 30)
                throw new DataRetrievalFailureException("Invalid publication configuration");
            var content = new PublishableContent(validated.name(), validated.description(), validated.method(), validated.upstreamBaseUrl(),
                    validated.upstreamPath(), validated.inputFields(), validated.upstreamAuth(), validated.upstreamTokenConfigured(),
                    validated.timeoutSeconds(), stored.timeoutDefaulted(),
                    validated.requestExample(), validated.responseExample());
            return new PublishedVersion(stored.apiId(), stored.versionNumber(), stored.sourceDraftId(), stored.sourceRevision(), content);
        } catch (JacksonException | IllegalArgumentException | NullPointerException failure) {
            throw new DataRetrievalFailureException("Invalid publication snapshot", failure);
        }
    }

    // 原始超时、示例和字段顺序直接读取，永不从生效快照反推。
    static StoredContent storedContent(ResultSet row, String prefix) throws SQLException {
        return new StoredContent(row.getString(prefix + "name"), row.getString(prefix + "description"), row.getString(prefix + "method"),
                row.getString(prefix + "upstream_base_url"), row.getString(prefix + "upstream_path"),
                row.getString(prefix + "input_fields_json"), row.getString(prefix + "upstream_auth"),
                row.getBytes(prefix + "upstream_token_ciphertext"), row.getObject(prefix + "timeout_seconds", Integer.class), row.getString(prefix + "request_example"),
                row.getString(prefix + "response_example"));
    }

    // 来源归属和建立冲突先判定，再把原始字段 JSON 解码为配置类型。
    static DraftContent content(StoredContent raw, ObjectMapper mapper) {
        try {
            ObjectNode body = DraftValidation.writableFields(new DraftContent(raw.name(), raw.description(), raw.method(), raw.upstreamBaseUrl(),
                    raw.upstreamPath(), null, raw.upstreamAuth(), null, raw.timeoutSeconds(), raw.requestExample(), raw.responseExample()), mapper);
            if (raw.inputFieldsJson() != null) {
                var fields = DraftValidation.readBody(raw.inputFieldsJson());
                if (fields == null || !fields.isArray()) throw new DataRetrievalFailureException("Invalid stored input fields");
                body.set("inputFields", fields);
            }
            var errors = new ArrayList<FieldError>();
            DraftContent content = DraftValidation.validateContent(body, errors);
            if (!errors.isEmpty()) throw new DataRetrievalFailureException("Invalid source configuration");
            return content.withTokenConfigured(DraftCredentials.configured(raw.upstreamAuth(), raw.ciphertext));
        } catch (JacksonException | IllegalArgumentException | NullPointerException failure) {
            throw new DataRetrievalFailureException("Invalid source configuration", failure);
        }
    }
}
