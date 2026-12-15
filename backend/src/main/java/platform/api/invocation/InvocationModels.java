package platform.api.invocation;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import platform.api.ApiInputs.InputField;
import platform.api.ApiInputs.InvocationMethod;
import platform.api.ApiInputs.Location;
import platform.api.PathTemplate;
import platform.api.UpstreamToken;
import tools.jackson.core.JsonToken;

// 调用快照只携带已经校验的配置和本次执行材料。
final class InvocationModels {
    // 仅容纳本模块共享的数据结构。
    private InvocationModels() { }

    record InvocationPayload(InvocationMethod method, Map<String, String> path, Map<String, String> query,
                             Optional<JsonBody> body) {
        // 每个位置独立冻结，正文必须与来访方法一致。
        InvocationPayload {
            path = Map.copyOf(path);
            query = Map.copyOf(query);
            if (body.isPresent() != method.hasJsonBody()
                    || body.isPresent() && (body.get().method() != method || !query.isEmpty()))
                throw new IllegalArgumentException("Invalid invocation payload");
        }
        // 诊断不输出路径和查询材料。
        @Override public String toString() { return "InvocationPayload[REDACTED]"; }
    }
    record JsonBody(InvocationMethod method, byte[] bytes, Map<String, JsonToken> fields) {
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
    record PublishedInvocation(UUID apiId, int versionNumber, InvocationMethod method, URI origin, PathTemplate template,
                               List<InputField> fields, int timeoutSeconds, Optional<UpstreamToken> upstreamToken) {
        // 受理前核实模板与字段一一对应，不能把坏快照当作调用者缺参。
        PublishedInvocation {
            fields = List.copyOf(fields);
            if (upstreamToken.isPresent() && !"https".equalsIgnoreCase(origin.getScheme()))
                throw new IllegalArgumentException("Invalid credential target");
            var names = fields.stream().filter(field -> field.location() == Location.PATH)
                    .map(InputField::name).collect(java.util.stream.Collectors.toSet());
            if (!template.names().equals(names)) throw new IllegalArgumentException("Invalid template fields");
        }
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
