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

    enum InvocationMethod { GET, POST }
    enum InputType { STRING, NUMBER, BOOLEAN, ARRAY, OBJECT }
    record InputField(String name, InputType type, boolean required) { }
    record QueryValue(String name, String value) {
        // 查询材料不能通过自动诊断字符串泄露。
        @Override public String toString() { return "QueryValue[REDACTED]"; }
    }
    sealed interface InvocationPayload permits GetQuery, PostJson {
        // 输入种类唯一决定来访方法。
        InvocationMethod method();
    }
    record GetQuery(List<QueryValue> values) implements InvocationPayload {
        // 固定解码后的查询项。
        GetQuery { values = List.copyOf(values); }
        // 查询只能用于 GET。
        @Override public InvocationMethod method() { return InvocationMethod.GET; }
    }
    record PostJson(byte[] bytes, Map<String, JsonToken> fields) implements InvocationPayload {
        // 将已检查的原文和顶层类型一起固定。
        PostJson { bytes = bytes.clone(); fields = Map.copyOf(fields); }
        // 发送时不暴露内部数组。
        @Override public byte[] bytes() { return bytes.clone(); }
        // JSON 正文只能用于 POST。
        @Override public InvocationMethod method() { return InvocationMethod.POST; }
        // 不在诊断中暴露任何提交内容。
        @Override public String toString() { return "PostJson[REDACTED]"; }
    }
    record PublishedInvocation(UUID apiId, int versionNumber, InvocationMethod method, URI target,
                               List<InputField> fields, int timeoutSeconds) {
        // 固定存储边界确认的字段顺序。
        PublishedInvocation { fields = List.copyOf(fields); }
        // 目标地址属于内部配置，不进入诊断输出。
        @Override public String toString() { return "PublishedInvocation[apiId=" + apiId + ", version=" + versionNumber + "]"; }
    }
    record AdmittedCall(UUID keyId, long ownerId, PublishedInvocation published, URI target, Optional<PostJson> body) {
        // 受理后仅 POST 有正文，且不得夹带查询。
        AdmittedCall {
            if (body.isPresent() != (published.method() == InvocationMethod.POST)
                    || body.isPresent() && target.getRawQuery() != null) throw new IllegalArgumentException("Invalid invocation payload");
        }
        // 已编码查询也属于敏感请求材料。
        @Override public String toString() { return "AdmittedCall[REDACTED]"; }
    }
    record UpstreamResponse(int status, byte[] body) { }
}
