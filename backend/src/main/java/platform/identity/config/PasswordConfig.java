package platform.identity.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

// @Configuration：这个类定义了交给 Spring 管理的对象。
@Configuration
public class PasswordConfig {

    // @Bean 在 Spring 里注册一个共享的 PasswordEncoder 对象。
    // Argon2 是一种慢速、安全的密码哈希算法。
    // 构造参数（按顺序）：盐长度、哈希长度、并行度、内存、迭代次数。
    //   盐 16 字节，哈希 32 字节，1 线程，
    //   内存 19 * 1024 KiB = 19 MiB，2 次迭代。
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2);
    }
}
