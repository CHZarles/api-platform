package platform.api.draft;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import static platform.api.draft.DraftModels.*;

@Entity
@Table(name = "api_draft")
class ApiDraft {
    @Id private UUID id;
    @Column(nullable = false, length = 128) private String name;
    @Column(length = 4096) private String description;
    @Column(length = 8) private String method;
    @Column(name = "upstream_base_url", columnDefinition = "text") private String upstreamBaseUrl;
    @Column(name = "upstream_path", columnDefinition = "text") private String upstreamPath;
    @Column(name = "input_fields_json", columnDefinition = "text") private String inputFieldsJson;
    @Column(name = "upstream_auth", length = 8) private String upstreamAuth;
    @Column(name = "upstream_token_ciphertext", columnDefinition = "bytea") private byte[] ciphertext;
    @Column(name = "timeout_seconds") private Integer timeoutSeconds;
    @Column(name = "request_example", columnDefinition = "text") private String requestExample;
    @Column(name = "response_example", columnDefinition = "text") private String responseExample;
    @Column(nullable = false, insertable = false, updatable = false) private long revision;
    @Column(name = "owner_api_id", insertable = false, updatable = false) private UUID ownerApiId;
    @Column(name = "base_version_number", insertable = false, updatable = false) private Integer baseVersionNumber;

    // 供 JPA 装载已保存的草稿。
    protected ApiDraft() { }

    // 示例原文直接存储，字段定义保留顺序及可空成员。
    ApiDraft(CreateDraft command, byte[] ciphertext, ObjectMapper mapper) {
        id = command.id();
        var draft = command.content();
        name = draft.name();
        description = draft.description();
        method = draft.method();
        upstreamBaseUrl = draft.upstreamBaseUrl();
        upstreamPath = draft.upstreamPath();
        inputFieldsJson = draft.inputFields() == null ? null : mapper.writeValueAsString(draft.inputFields());
        upstreamAuth = draft.upstreamAuth();
        this.ciphertext = ciphertext == null ? null : ciphertext.clone();
        timeoutSeconds = draft.timeoutSeconds();
        requestExample = draft.requestExample();
        responseExample = draft.responseExample();
    }

    // 修订只由数据库默认值和条件更新管理。
    long revision() {
        return revision;
    }

    // 旧入口只识别初始来源，永久归属不随工作槽释放而改变。
    boolean initialSource() {
        return ownerApiId == null && baseVersionNumber == null;
    }

    // 保存或发布只使用当前行的凭据，不暴露实体数组。
    byte[] ciphertext() {
        DraftCredentials.configured(upstreamAuth, ciphertext);
        return ciphertext == null ? null : ciphertext.clone();
    }

    // 详情只从已保存的配置构造，不生成发布状态或调用地址。
    DraftDetail detail(ObjectMapper mapper) {
        return content(mapper).detail(id);
    }

    // 发布只读取已持久化字段，不使用请求中的配置。
    DraftContent content(ObjectMapper mapper) {
        return DraftSnapshots.content(new DraftSnapshots.StoredContent(name, description, method, upstreamBaseUrl,
                upstreamPath, inputFieldsJson, upstreamAuth, ciphertext, timeoutSeconds, requestExample, responseExample), mapper);
    }
}
