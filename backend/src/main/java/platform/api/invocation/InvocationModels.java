package platform.api.invocation;

import java.net.URI;
import java.util.List;
import java.util.UUID;

// 调用快照只携带已经校验的配置和本次执行材料。
final class InvocationModels {
    // 仅容纳本模块共享的数据结构。
    private InvocationModels() { }

    enum InputType { STRING, NUMBER, BOOLEAN, ARRAY, OBJECT }
    record InputField(String name, InputType type, boolean required) { }
    record QueryValue(String name, String value) {
        // 查询材料不能通过自动诊断字符串泄露。
        @Override public String toString() { return "QueryValue[REDACTED]"; }
    }
    record PublishedGet(UUID apiId, int versionNumber, URI target, List<InputField> fields, int timeoutSeconds) {
        // 固定存储边界确认的字段顺序。
        PublishedGet { fields = List.copyOf(fields); }
        // 目标地址属于内部配置，不进入诊断输出。
        @Override public String toString() { return "PublishedGet[apiId=" + apiId + ", version=" + versionNumber + "]"; }
    }
    record AdmittedCall(UUID keyId, long ownerId, PublishedGet published, URI target) {
        // 已编码查询也属于敏感请求材料。
        @Override public String toString() { return "AdmittedCall[REDACTED]"; }
    }
    record UpstreamResponse(int status, byte[] body) { }
}
