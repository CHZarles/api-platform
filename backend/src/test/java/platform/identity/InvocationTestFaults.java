package platform.identity;

import java.util.UUID;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

// 只按单个真实 HTTP 请求注入存储故障，不伪造账号、配置、Key 或查询结果。
@TestConfiguration(proxyBeanMethods = false)
class InvocationTestFaults {
    static final String HEADER = "X-Test-Invocation-Fault";
    static volatile AccountStatusTestFaults.Gate publication;

    // 复用既有测试时钟，仅用于网页会话期限，不改变上游的单调截止时间。
    @Bean
    @Primary
    AuthApiTests.MutableClock invocationClock() {
        return new AuthApiTests.MutableClock(AuthApiTests.TEST_NOW);
    }

    // 仅测试上下文包装真实数据库边界，未标记请求完整访问 PostgreSQL。
    @Bean
    static BeanPostProcessor invocationFaults() {
        return new BeanPostProcessor() {
            // 指定读取失败时抛出基础设施错误，其他操作调用真实 JDBC 方法。
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof JdbcTemplate jdbc) {
                    return mock(JdbcTemplate.class,
                            withSettings().spiedInstance(jdbc).defaultAnswer(InvocationTestFaults::database));
                }
                return bean;
            }

            // 在受理事务结束确认时失败，检查预备成功或拒绝都不能先交付。
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ConfigurableTransactionManager manager) {
                    manager.addListener(new TransactionExecutionListener() {
                        // 没有业务写入的受理也必须等待事务确认再调用上游。
                        @Override
                        public void afterCommit(TransactionExecution transaction, Throwable failure) {
                            if ("invocation-admit".equals(transaction.getTransactionName())
                                    && failure == null && marker().equals("end")) {
                                throw new TransactionSystemException("test invocation transaction confirmation failed");
                            }
                        }
                    });
                }
                return bean;
            }
        };
    }

    // 故障标记属于当前请求，不能污染同时执行的管理或调用请求。
    private static String marker() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? java.util.Objects.toString(attributes.getRequest().getHeader(HEADER), "") : "";
    }

    // 发布暂停在真实插入之后；读取故障也仅对指定请求生效。
    private static Object database(InvocationOnMock invocation) throws Throwable {
        if (invocation.getArguments().length > 0 && invocation.getArgument(0) instanceof String sql) {
            String fault = marker();
            if (fault.startsWith("pause-publication-") && sql.startsWith("INSERT INTO api_config_version")
                    && invocation.getMethod().isVarArgs()) {
                Object result = invocation.callRealMethod();
                var gate = publication;
                gate.publicationApiId = (UUID) ((Object[]) invocation.getRawArguments()[1])[0];
                gate.pause();
                if (fault.equals("pause-publication-rollback")) {
                    throw new DataAccessResourceFailureException("test rollback after publication insert");
                }
                return result;
            }
            if (fault.equals("key-read") && sql.contains("FROM api_key")
                    || fault.equals("version-read") && sql.contains("JOIN api_config_version v")) {
                throw new DataAccessResourceFailureException("test invocation database read failed");
            }
        }
        return invocation.callRealMethod();
    }
}
