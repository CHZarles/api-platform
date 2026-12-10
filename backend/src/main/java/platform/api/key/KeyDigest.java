package platform.api.key;

// 摘要只在调用边界之间传递，复制字节并隐藏诊断内容。
public final class KeyDigest {
    private final byte[] bytes;

    // 只允许本模块从规范凭证构造 SHA-256 摘要。
    KeyDigest(byte[] bytes) {
        if (bytes.length != 32) throw new IllegalArgumentException("Invalid digest length");
        this.bytes = bytes.clone();
    }

    // 数据库绑定使用独立副本，避免外部修改认证材料。
    byte[] bytes() { return bytes.clone(); }

    // 日志和异常诊断不得包含摘要。
    @Override public String toString() { return "KeyDigest[REDACTED]"; }
}
