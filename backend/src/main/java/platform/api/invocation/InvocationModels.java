package platform.api.invocation;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.core.JsonToken;

// 调用快照只携带已经校验的配置和本次执行材料。
final class InvocationModels {
    // 仅容纳本模块共享的数据结构。
    private InvocationModels() { }

    enum InvocationMethod {
        GET, POST, PUT, PATCH;

        // 每个开放方法都必须明确采用查询还是 JSON 正文。
        boolean hasJsonBody() {
            return switch (this) {
                case GET -> false;
                case POST, PUT, PATCH -> true;
            };
        }
    }
    enum InputType { STRING, NUMBER, BOOLEAN, ARRAY, OBJECT }
    record InputField(String name, InputType type, boolean required) { }
    record QueryValue(String name, String value) {
        // 查询材料不能通过自动诊断字符串泄露。
        @Override public String toString() { return "QueryValue[REDACTED]"; }
    }
    sealed interface InvocationPayload permits GetQuery, JsonBody {
        // 保留实际来访方法供受理时与版本核对。
        InvocationMethod method();
    }
    record GetQuery(List<QueryValue> values) implements InvocationPayload {
        // 固定解码后的查询项。
        GetQuery { values = List.copyOf(values); }
        // 查询只能用于 GET。
        @Override public InvocationMethod method() { return InvocationMethod.GET; }
    }
    record JsonBody(InvocationMethod method, byte[] bytes, Map<String, JsonToken> fields) implements InvocationPayload {
        // 仅允许正文方法，将已检查的原文和顶层类型一起固定。
        JsonBody {
            if (!method.hasJsonBody()) throw new IllegalArgumentException("Invalid body method");
            bytes = bytes.clone();
            fields = Map.copyOf(fields);
        }
        // 发送时不暴露内部数组。
        @Override public byte[] bytes() { return bytes.clone(); }
        // 不在诊断中暴露任何提交内容。
        @Override public String toString() { return "JsonBody[REDACTED]"; }
    }
    record PublishedInvocation(UUID apiId, int versionNumber, InvocationMethod method, URI target,
                               List<InputField> fields, int timeoutSeconds) {
        // 固定存储边界确认的字段顺序。
        PublishedInvocation { fields = List.copyOf(fields); }
        // 目标地址属于内部配置，不进入诊断输出。
        @Override public String toString() { return "PublishedInvocation[apiId=" + apiId + ", version=" + versionNumber + "]"; }
    }
    record AdmittedCall(UUID keyId, long ownerId, PublishedInvocation published, URI target, Optional<JsonBody> body) {
        // 正文须与受理版本的方法一致，且不得夹带查询。
        AdmittedCall {
            if (body.isPresent() != published.method().hasJsonBody()
                    || body.isPresent() && (body.get().method() != published.method() || target.getRawQuery() != null))
                throw new IllegalArgumentException("Invalid invocation payload");
        }
        // 已编码查询也属于敏感请求材料。
        @Override public String toString() { return "AdmittedCall[REDACTED]"; }
    }
    record UpstreamResponse(int status, byte[] body) { }
}
