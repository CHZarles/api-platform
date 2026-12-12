package platform.api.draft;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import static platform.api.draft.DraftModels.*;

final class DraftSnapshots {
    // 原始配置和发布快照共享存储解码，不共用可变状态。
    private DraftSnapshots() { }

    // 已发布字段按显式前缀读取，避免联表时混入原始草稿列。
    static PublishedVersion version(ResultSet row, String prefix, ObjectMapper mapper) throws SQLException {
        try {
            List<PublishedInputField> fields = mapper.readValue(row.getString(prefix + "input_fields_json"),
                    mapper.getTypeFactory().constructCollectionType(List.class, PublishedInputField.class));
            var content = new PublishableContent(row.getString(prefix + "name"), row.getString(prefix + "description"),
                    row.getString(prefix + "method"), row.getString(prefix + "upstream_base_url"),
                    row.getString(prefix + "upstream_path"), fields, row.getString(prefix + "upstream_auth"),
                    row.getInt(prefix + "timeout_seconds"), row.getBoolean(prefix + "timeout_defaulted"),
                    row.getString(prefix + "request_example"), row.getString(prefix + "response_example"));
            return new PublishedVersion(row.getObject(prefix + "api_id", UUID.class), row.getInt(prefix + "version_number"),
                    row.getObject(prefix + "source_draft_id", UUID.class), row.getLong(prefix + "source_revision"), content);
        } catch (JacksonException | IllegalArgumentException | NullPointerException failure) {
            throw new DataRetrievalFailureException("Invalid publication snapshot", failure);
        }
    }

    // 原始超时、示例和字段顺序直接读取，永不从生效快照反推。
    static DraftContent content(ResultSet row, ObjectMapper mapper) throws SQLException {
        try {
            String serialized = row.getString("input_fields_json");
            List<InputField> fields = serialized == null ? null : mapper.readValue(serialized,
                    mapper.getTypeFactory().constructCollectionType(List.class, InputField.class));
            return new DraftContent(row.getString("name"), row.getString("description"), row.getString("method"),
                    row.getString("upstream_base_url"), row.getString("upstream_path"), fields,
                    row.getString("upstream_auth"), row.getObject("timeout_seconds", Integer.class),
                    row.getString("request_example"), row.getString("response_example"));
        } catch (JacksonException | IllegalArgumentException | NullPointerException failure) {
            throw new DataRetrievalFailureException("Invalid source configuration", failure);
        }
    }
}
