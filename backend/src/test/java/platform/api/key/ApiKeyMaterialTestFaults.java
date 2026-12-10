package platform.api.key;

import java.security.SecureRandom;
import java.util.Arrays;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@TestConfiguration(proxyBeanMethods = false)
public class ApiKeyMaterialTestFaults {
    // 仅带测试请求标记时替换材料，生产生成器和无标记请求保持原实现。
    @Bean
    static BeanPostProcessor materialFaults() {
        return new BeanPostProcessor() {
            // 固定代理在启动时安装，不在并发请求期间改动存根。
            @Override public Object postProcessBeforeInitialization(Object bean, String name) {
                if (!(bean instanceof ApiKeyMaterial material)) return bean;
                return org.mockito.Mockito.mock(ApiKeyMaterial.class, org.mockito.Mockito.withSettings().spiedInstance(material)
                        .defaultAnswer(invocation -> {
                            if (invocation.getMethod().getName().equals("generate")
                                    && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request) {
                                String marker = request.getRequest().getHeader("X-Test-Account-State-Fault");
                                if ("key-generator-fail".equals(marker)) throw new IllegalStateException("test random unavailable");
                                if ("key-fixed-material".equals(marker)) return new ApiKeyMaterial(new SecureRandom() {
                                    // 两个公开编号共享候选材料，用真实唯一约束验证摘要冲突分类。
                                    @Override public void nextBytes(byte[] bytes) { Arrays.fill(bytes, (byte) 37); }
                                }).generate();
                            }
                            return invocation.callRealMethod();
                        }));
            }
        };
    }
}
