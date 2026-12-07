package platform.identity;

import org.springframework.boot.builder.SpringApplicationBuilder;

// 仅在 test-run 启动，用现有会话故障注入器支持真实浏览器恢复验收。
public final class PasswordBrowserFixture {
    // 复用正式应用配置，故障标记只存在于测试类路径，不进入生产 JAR。
    public static void main(String[] arguments) {
        new SpringApplicationBuilder(IdentityApplication.class, SessionFault.Configuration.class).run(arguments);
    }
}
