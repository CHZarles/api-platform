package platform.api.draft;

import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import platform.api.UpstreamToken;
import platform.api.UpstreamTokenCodec;
import platform.api.UpstreamTokenCodec.DraftBinding;

final class DraftCredentials {
    // 初始和工作草稿共享同一套保存规则。
    private DraftCredentials() { }

    // 读取只校验认证组合和封装格式，不依赖当前密钥。
    static Boolean configured(String auth, byte[] ciphertext) {
        if ("BEARER".equals(auth)) {
            if (ciphertext == null) return false;
            if (UpstreamTokenCodec.hasFormat(ciphertext)) return true;
        } else if ((auth == null || "NONE".equals(auth)) && ciphertext == null) return null;
        throw new DataRetrievalFailureException("Invalid upstream credential metadata");
    }

    // 仅显式选择 Bearer 且省略新值才验证并保持旧密文，清除与替换不解密旧值。
    static byte[] save(UpstreamTokenCodec codec, UUID id, String auth, Optional<UpstreamToken> replacement,
                       byte[] current) {
        if (!"BEARER".equals(auth)) return null;
        var binding = new DraftBinding(id);
        if (replacement.isPresent()) return codec.seal(binding, replacement.get());
        if (current != null) codec.open(binding, current);
        return current;
    }
}
