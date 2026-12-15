package platform.api.draft;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import platform.api.UpstreamToken;

final class DraftModels {
    // 类型只描述已填写配置，不注入发布或调用默认值。
    private DraftModels() { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InputField(String location, String name, String type, Boolean required) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DraftContent(String name, String description, String method, String upstreamBaseUrl,
                       String upstreamPath, List<InputField> inputFields, String upstreamAuth,
                       Boolean upstreamTokenConfigured, Integer timeoutSeconds, String requestExample, String responseExample) {
        // 只在持久化结果确定后附加认证元数据。
        DraftContent withTokenConfigured(Boolean configured) {
            return new DraftContent(name, description, method, upstreamBaseUrl, upstreamPath, inputFields,
                    upstreamAuth, configured, timeoutSeconds, requestExample, responseExample);
        }

        // 用同一配置构造回执，避免提交后另读产生竞争结果。
        DraftDetail detail(UUID id) {
            return new DraftDetail(id, name, "DRAFT", description, method, upstreamBaseUrl, upstreamPath,
                    inputFields, upstreamAuth, upstreamTokenConfigured, timeoutSeconds, requestExample, responseExample);
        }
    }

    record CreateDraft(UUID id, DraftContent content, Optional<UpstreamToken> replacement) {
        // 创建命令不输出请求内容。
        @Override public String toString() { return "CreateDraft[REDACTED]"; }
    }
    record UpdateDraft(long revision, DraftContent content, Optional<UpstreamToken> replacement) {
        // 保存命令不输出请求内容。
        @Override public String toString() { return "UpdateDraft[REDACTED]"; }
    }
    record PublishCommand(long revision) { }
    record PublishedInputField(String location, String name, String type, boolean required) {
        // 已发布行必须完整，损坏存储不能作为成功快照返回。
        PublishedInputField {
            java.util.Objects.requireNonNull(location);
            java.util.Objects.requireNonNull(name);
            java.util.Objects.requireNonNull(type);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PublishableContent(String name, String description, String method, String upstreamBaseUrl,
                              String upstreamPath, List<PublishedInputField> inputFields, String upstreamAuth,
                              Boolean upstreamTokenConfigured, int timeoutSeconds, boolean timeoutDefaulted,
                              String requestExample, String responseExample) {
        // 复制字段集合，避免快照被调用方修改。
        PublishableContent {
            java.util.Objects.requireNonNull(name);
            java.util.Objects.requireNonNull(method);
            java.util.Objects.requireNonNull(upstreamBaseUrl);
            java.util.Objects.requireNonNull(upstreamPath);
            java.util.Objects.requireNonNull(upstreamAuth);
            inputFields = List.copyOf(inputFields);
        }
    }

    record PublishedVersion(UUID apiId, int versionNumber, UUID sourceDraftId, long sourceRevision,
                            PublishableContent configuration) { }
    enum ApiStatus {
        PUBLISHED, UNPUBLISHED, ARCHIVED;

        // 数据库中的未知状态沿用读取故障处理，不能作为在线状态返回。
        static ApiStatus fromDatabase(String value) {
            try {
                return valueOf(value);
            } catch (IllegalArgumentException | NullPointerException failure) {
                throw new org.springframework.dao.DataRetrievalFailureException("Invalid stored API status", failure);
            }
        }
    }
    record AdminApiState(UUID apiId, String invocationPath, UUID sourceDraftId, long sourceRevision,
                         int versionNumber, ApiStatus status) { }
    record EditableDraftDetail(DraftDetail draft, long revision) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DraftDetail(UUID id, String name, String status, String description, String method,
                       String upstreamBaseUrl, String upstreamPath, List<InputField> inputFields,
                       String upstreamAuth, Boolean upstreamTokenConfigured, Integer timeoutSeconds,
                       String requestExample, String responseExample) { }

    record DraftSummary(UUID id, String name, String status) { }
    record DraftPage(List<DraftSummary> items, UUID nextAfter) { }
}
