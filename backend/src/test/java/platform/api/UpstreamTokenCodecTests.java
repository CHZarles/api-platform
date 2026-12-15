package platform.api;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static platform.api.UpstreamTokenCodec.*;

class UpstreamTokenCodecTests {
    @TempDir Path directory;

    // 只接受完整的原始 ASCII Token，认证方案只由平台生成。
    @Test
    void validatesOriginalTokenWithoutTrimmingOrDecoding() {
        String value = UUID.randomUUID() + "._~+/==";
        var token = UpstreamToken.parse(value).orElseThrow();
        assertThat(token.authorizationValue().equals("Bearer " + value)).isTrue();
        assertThat(token.toString().contains(value)).isFalse();
        for (String invalid : List.of("", "=", "a=b", "Bearer a", " a", "a ", "a\n", "a\r\nb", "后缀"))
            assertThat(UpstreamToken.parse(invalid)).isEmpty();
    }

    // 同值重写产生新密文；跨草稿、跨版本和标签篡改都不能还原凭据。
    @Test
    void authenticatesTheExactSourceAndVersion() throws Exception {
        Path file = directory.resolve("key");
        Files.writeString(file, randomKey() + "\n");
        var codec = new UpstreamTokenCodec(file.toString());
        UUID id = UUID.randomUUID();
        var draft = new DraftBinding(id);
        var version = new VersionBinding(id, 1);
        var token = UpstreamToken.parse(UUID.randomUUID().toString()).orElseThrow();
        byte[] sealed = codec.seal(draft, token);
        assertThat(java.util.Arrays.equals(sealed, codec.seal(draft, token))).isFalse();
        assertThatThrownBy(() -> codec.open(new DraftBinding(UUID.randomUUID()), sealed)).isInstanceOf(CredentialFailure.class);
        assertThatThrownBy(() -> codec.open(version, sealed)).isInstanceOf(CredentialFailure.class);
        byte[] published = codec.rebind(draft, version, sealed);
        assertThatThrownBy(() -> codec.open(new VersionBinding(id, 2), published)).isInstanceOf(CredentialFailure.class);
        Files.writeString(file, randomKey());
        assertThat(codec.open(version, published).authorizationValue().equals(token.authorizationValue())).isTrue();
        var other = new UpstreamTokenCodec(file.toString());
        assertThatThrownBy(() -> other.open(version, published)).isInstanceOf(CredentialFailure.class).hasNoCause();
        published[published.length - 1] ^= 1;
        assertThat(UpstreamTokenCodec.hasFormat(published)).isTrue();
        assertThatThrownBy(() -> codec.open(version, published)).isInstanceOf(CredentialFailure.class).hasNoCause();
        published[0] = 2;
        assertThat(UpstreamTokenCodec.hasFormat(published)).isFalse();
    }

    // 未配置时加密不可用；显式配置无效时不能启动或保留底层错误。
    @Test
    void rejectsInvalidKeyFilesWithoutGeneratingFallbackKeys() throws Exception {
        var absent = new UpstreamTokenCodec(null);
        var token = UpstreamToken.parse(UUID.randomUUID().toString()).orElseThrow();
        assertThatThrownBy(() -> absent.seal(new DraftBinding(UUID.randomUUID()), token)).isInstanceOf(CredentialFailure.class);
        Path file = directory.resolve("missing");
        assertThatThrownBy(() -> new UpstreamTokenCodec("")).isInstanceOf(IllegalStateException.class).hasNoCause();
        assertThatThrownBy(() -> new UpstreamTokenCodec(file.toString())).isInstanceOf(IllegalStateException.class).hasNoCause();
        String key = randomKey();
        for (String invalid : List.of("", key + "\r\n", key + "\n\n", key.substring(0, 43),
                key.substring(0, 42) + "B=", key.substring(0, 40))) {
            Files.writeString(file, invalid);
            assertThatThrownBy(() -> new UpstreamTokenCodec(file.toString())).isInstanceOf(IllegalStateException.class).hasNoCause();
        }
    }

    // 每个测试临时生成独立的部署密钥。
    private static String randomKey() {
        return Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    }
}
