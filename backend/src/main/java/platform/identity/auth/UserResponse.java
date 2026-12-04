package platform.identity.auth;

// 登录/身份接口里返回的“用户”信息。
// id 用字符串，避免前端处理大整数时数字精度丢失。
// record 会自动生成构造器和 getter，无需手写。
public record UserResponse(
        String id,       // 用户 ID（字符串形式）
        String username, // 登录名
        String role) {   // 角色名
}
