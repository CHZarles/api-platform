package platform.identity.auth;

import java.time.Instant;

// 登录成功和 GET /api/auth/me 共用的响应体。
// user：当前用户信息；expiresAt：会话固定到期时间。
// record 会自动生成构造器和 getter，无需手写。
public record CurrentUserResponse(
        UserResponse user,    // 当前用户信息
        Instant expiresAt,    // 会话固定到期时间
        boolean mustChangePassword) { // 是否只能进入改密流程
}
