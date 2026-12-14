package platform.api.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import static platform.api.catalog.CatalogModels.*;

@Service
class ApiCatalogService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate reads;

    // 目录使用主库上的独立只读事务，不取得管理写入锁。
    ApiCatalogService(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        reads = new TransactionTemplate(manager);
        reads.setName("api-catalog-read");
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // 多取一项判断下一页，只读取列表允许公开的两列。
    CatalogPage list(UUID after) {
        return reads.execute(status -> {
            String sql = "SELECT a.api_id, v.name FROM platform_api a JOIN api_config_version v"
                    + " ON v.api_id=a.api_id AND v.version_number=a.current_version_number"
                    + " WHERE a.status='PUBLISHED'"
                    + (after == null ? "" : " AND a.api_id > ?") + " ORDER BY a.api_id LIMIT 51";
            var items = jdbc.query(sql, (row, index) -> new CatalogSummary(row.getObject("api_id", UUID.class), row.getString("name")),
                    after == null ? new Object[0] : new Object[]{after});
            return new CatalogPage(items.subList(0, Math.min(50, items.size())), items.size() > 50 ? items.get(49).apiId() : null);
        });
    }

    // 按平台编号直接投影已发布版本，不读取来源草稿或上游配置。
    Optional<CatalogDetail> find(UUID apiId) {
        return reads.execute(status -> jdbc.query("""
                SELECT a.api_id, v.version_number, v.name, v.description, v.method,
                       v.input_fields_json, v.request_example, v.response_example
                FROM platform_api a JOIN api_config_version v
                  ON v.api_id=a.api_id AND v.version_number=a.current_version_number
                WHERE a.api_id = ? AND a.status='PUBLISHED'
                """, (row, index) -> detail(row), apiId).stream().findFirst());
    }

    // 在存储边界完整解码字段，损坏快照不能补默认值后返回成功。
    private CatalogDetail detail(ResultSet row) throws SQLException {
        try {
            String method = row.getString("method");
            String location = switch (method) {
                case "GET" -> "QUERY";
                case "POST", "PUT", "PATCH" -> "BODY";
                case null, default -> throw new IllegalArgumentException("Invalid method");
            };
            var names = new HashSet<String>();
            var fields = new ArrayList<CatalogInputField>();
            var stored = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(row.getString("input_fields_json"));
            if (stored == null || !stored.isArray() || stored.size() > 100) throw new IllegalArgumentException("Invalid field array");
            for (var field : stored) {
                if (!field.isObject() || field.size() != 4 || !field.path("location").isString() || !field.path("name").isString()
                        || !field.path("type").isString() || !field.path("required").isBoolean()
                        || !location.equals(field.path("location").asText())
                        || !Set.of("STRING", "NUMBER", "BOOLEAN", "ARRAY", "OBJECT").contains(field.path("type").asText())) {
                    throw new IllegalArgumentException("Invalid input field");
                }
                String name = field.path("name").asText();
                if (name.matches("\\p{IsWhite_Space}*") || name.codePointCount(0, name.length()) > 128
                        || name.indexOf(0) >= 0 || !names.add(name)) throw new IllegalArgumentException("Invalid field name");
                fields.add(new CatalogInputField(location, name,
                        field.path("type").asText(), field.path("required").asBoolean()));
            }
            return new CatalogDetail(row.getObject("api_id", UUID.class), row.getInt("version_number"), row.getString("name"),
                    row.getString("description"), method, fields,
                    row.getString("request_example"), row.getString("response_example"), "/api/invoke/" + row.getObject("api_id", UUID.class));
        } catch (JacksonException | IllegalArgumentException failure) {
            throw new DataRetrievalFailureException("Invalid catalog snapshot", failure);
        }
    }
}
