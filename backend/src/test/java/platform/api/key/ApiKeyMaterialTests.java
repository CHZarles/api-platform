package platform.api.key;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ApiKeyMaterialTests {
    // 固定随机源验证恰好读取 32 字节，摘要覆盖整个带前缀的 ASCII 凭证。
    @Test
    void canonicalMaterialHasExactEntropyInputAndWholeSecretDigest() throws Exception {
        var material = new ApiKeyMaterial(new SecureRandom() {
            // 用可预测字节验证编码和输入长度，不以样本数量推断随机强度。
            @Override public void nextBytes(byte[] bytes) {
                assertThat(bytes.length).isEqualTo(32);
                for (int index = 0; index < bytes.length; index++) bytes[index] = (byte) index;
            }
        });
        var candidate = material.generate();
        assertThat(candidate.secret().matches("apk_[A-Za-z0-9_-]{43}")).isTrue();
        byte[] decoded = Base64.getUrlDecoder().decode(candidate.secret().substring(4));
        assertThat(decoded.length).isEqualTo(32);
        assertThat(Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)
                .equals(candidate.secret().substring(4))).isTrue();
        assertThat(Arrays.equals(candidate.digest(), MessageDigest.getInstance("SHA-256")
                .digest(candidate.secret().getBytes(StandardCharsets.US_ASCII)))).isTrue();
        assertThat(candidate.toString().contains(candidate.secret())).isFalse();
        var created = new ApiKeyService.Created(new KeyMetadata(UUID.randomUUID(), Instant.EPOCH, null), candidate.secret());
        assertThat(created.toString().contains(candidate.secret())).isFalse();
    }

    // 随机源故障必须在开启事务之前变成明确失败，不携带异常中的秘密。
    @Test
    void generatorFailureDoesNotOpenTransactionOrPersist() {
        var materials = new ApiKeyMaterial(new SecureRandom() {
            // 模拟 JDK 随机源失败，不提供任何候选值。
            @Override public void nextBytes(byte[] bytes) { throw new IllegalStateException("test random unavailable"); }
        });
        assertThatThrownBy(materials::generate).isInstanceOf(IllegalStateException.class);
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var entities = mock(jakarta.persistence.EntityManager.class);
        var service = new ApiKeyService(entities, null, null, materials, java.time.Clock.systemUTC(), manager);
        assertThat(service.create(null, Instant.MAX, new CreateKey(UUID.randomUUID())))
                .isEqualTo(new ApiKeyService.CreateRejected(ApiKeyService.CreateFailure.ROLLED_BACK));
        org.mockito.Mockito.verifyNoInteractions(manager, entities);
    }
}
