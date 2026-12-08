package platform.api.draft;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.UUID;

final class DraftModels {
    // 类型只描述已填写配置，不注入发布或调用默认值。
    private DraftModels() { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InputField(String location, String name, String type, Boolean required) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DraftContent(String name, String description, String method, String upstreamBaseUrl,
                       String upstreamPath, List<InputField> inputFields, String upstreamAuth,
                       Integer timeoutSeconds, String requestExample, String responseExample) {
        // 用同一配置构造回执，避免提交后另读产生竞争结果。
        DraftDetail detail(UUID id) {
            return new DraftDetail(id, name, "DRAFT", description, method, upstreamBaseUrl, upstreamPath,
                    inputFields, upstreamAuth, timeoutSeconds, requestExample, responseExample);
        }
    }

    record CreateDraft(UUID id, DraftContent content) { }
    record UpdateDraft(long revision, DraftContent content) { }
    record EditableDraftDetail(DraftDetail draft, long revision) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DraftDetail(UUID id, String name, String status, String description, String method,
                       String upstreamBaseUrl, String upstreamPath, List<InputField> inputFields,
                       String upstreamAuth, Integer timeoutSeconds, String requestExample, String responseExample) { }

    record DraftSummary(UUID id, String name, String status) { }
    record DraftPage(List<DraftSummary> items, UUID nextAfter) { }
}
