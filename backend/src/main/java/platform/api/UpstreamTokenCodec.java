package platform.api;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class UpstreamTokenCodec {
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final byte FORMAT = 1;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public sealed interface Binding permits DraftBinding, VersionBinding { }
    public record DraftBinding(UUID draftId) implements Binding {
        // 草稿绑定必须指向确定的来源。
        public DraftBinding { Objects.requireNonNull(draftId); }
    }
    public record VersionBinding(UUID apiId, int versionNumber) implements Binding {
        // 版本绑定必须使用完整主键。
        public VersionBinding {
            Objects.requireNonNull(apiId);
            if (versionNumber < 1) throw new IllegalArgumentException("Invalid version number");
        }
    }
    public static final class CredentialFailure extends RuntimeException {
        // 不保留底层异常、密钥或密文。
        private CredentialFailure() { super("Upstream credential unavailable"); }
    }

    // 未指定文件时仅允许不需要加解密的操作。
    public UpstreamTokenCodec(String keyFile) {
        key = keyFile == null ? null : loadKey(keyFile);
    }

    // 只接受规范的 32 字节标准 Base64 编码和可选的单个末尾换行。
    private static SecretKeySpec loadKey(String keyFile) {
        try (var input = Files.newInputStream(Path.of(keyFile))) {
            String encoded = new String(input.readNBytes(46), StandardCharsets.US_ASCII);
            if (encoded.endsWith("\n")) encoded = encoded.substring(0, encoded.length() - 1);
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length != 32 || !Base64.getEncoder().encodeToString(bytes).equals(encoded))
                throw new IllegalArgumentException();
            return new SecretKeySpec(bytes, "AES");
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("Invalid upstream token key configuration");
        }
    }

    // 元数据只检查封装格式，不尝试解密或判断密钥是否匹配。
    public static boolean hasFormat(byte[] ciphertext) {
        return ciphertext != null && ciphertext.length >= 1 + IV_BYTES + 1 + TAG_BYTES && ciphertext[0] == FORMAT;
    }

    // 每次加密独立生成 IV，保存格式字节、IV、密文及认证标签。
    public byte[] seal(Binding binding, UpstreamToken token) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, binding, iv).doFinal(token.plaintext());
            return ByteBuffer.allocate(1 + IV_BYTES + encrypted.length).put(FORMAT).put(iv).put(encrypted).array();
        } catch (GeneralSecurityException | RuntimeException failure) {
            throw new CredentialFailure();
        }
    }

    // 标签验证成功后再按完整 ASCII 语法还原凭据，非 ASCII 字节无法匹配。
    public UpstreamToken open(Binding binding, byte[] ciphertext) {
        if (!hasFormat(ciphertext)) throw new CredentialFailure();
        try {
            byte[] iv = java.util.Arrays.copyOfRange(ciphertext, 1, 1 + IV_BYTES);
            byte[] plaintext = cipher(Cipher.DECRYPT_MODE, binding, iv)
                    .doFinal(ciphertext, 1 + IV_BYTES, ciphertext.length - 1 - IV_BYTES);
            return UpstreamToken.parse(new String(plaintext, StandardCharsets.US_ASCII)).orElseThrow();
        } catch (GeneralSecurityException | RuntimeException failure) {
            throw new CredentialFailure();
        }
    }

    // 从草稿发布或从版本复制时必须验证原绑定并用新绑定重新加密。
    public byte[] rebind(Binding source, Binding target, byte[] ciphertext) {
        return ciphertext == null ? null : seal(target, open(source, ciphertext));
    }

    // 每次操作独立建立密码器，归属文本只从已校验的主键生成。
    private Cipher cipher(int mode, Binding binding, byte[] iv) throws GeneralSecurityException {
        if (key == null) throw new CredentialFailure();
        String aad = switch (binding) {
            case DraftBinding draft -> "bearer/1/draft/" + draft.draftId();
            case VersionBinding version -> "bearer/1/version/" + version.apiId() + "/" + version.versionNumber();
        };
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
