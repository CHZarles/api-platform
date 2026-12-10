package platform.identity;

import jakarta.persistence.PersistenceException;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.spi.BootstrapContext;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.jpa.boot.spi.IntegratorProvider;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration(proxyBeanMethods = false)
class ApiKeyTestFaults {
    // 真实 INSERT 完成后、flush 返回前注入故障，保证失败属于写回调内回滚。
    @Bean
    HibernatePropertiesCustomizer keyInsertFaults() {
        return properties -> properties.put("hibernate.integrator_provider", (IntegratorProvider) () -> java.util.List.of(new Integrator() {
            // 仅测试上下文安装实体写后监听器，生产流程没有测试查询或 Gate。
            @Override public void integrate(Metadata metadata, BootstrapContext context, SessionFactoryImplementor factory) {
                factory.getServiceRegistry().getService(EventListenerRegistry.class)
                        .appendListeners(EventType.POST_INSERT, new PostInsertEventListener() {
                            // 已执行 SQL 的 Key 事务可暂停或抛错，其他实体完全使用真实路径。
                            @Override public void onPostInsert(PostInsertEvent event) {
                                if (!event.getPersister().getEntityName().equals("platform.api.key.ApiKey")) return;
                                String marker = AccountStatusTestFaults.marker();
                                if (marker.startsWith("key-create-after-write")) {
                                    if (marker.contains("paused")) AccountStatusTestFaults.gate.pause();
                                    if (marker.endsWith("fail")) throw new PersistenceException("test failure after real Key insert");
                                }
                            }
                        });
            }
        }));
    }
}
