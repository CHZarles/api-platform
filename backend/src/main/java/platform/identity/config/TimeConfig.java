package platform.identity.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// @Configuration：这个类定义交给 Spring 管理的配置。
@Configuration
public class TimeConfig {

    // 生产环境用系统 UTC 时钟；测试里会用可拨动的时钟替换它。
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
