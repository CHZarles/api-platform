package platform.identity;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import platform.identity.auth.PlatformUserDetailsService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

// 故障按单个 HTTP 请求标记，避免并发请求动态修改 Mockito 存根。
@TestConfiguration(proxyBeanMethods = false)
class AccountStatusTestFaults {

    static final String HEADER = "X-Test-Account-State-Fault";
    static volatile Gate gate;

    @Bean
    @Primary
    // 为期限和锁等待测试提供可拨动的应用时钟。
    AuthApiTests.MutableClock accountClock() {
        return new AuthApiTests.MutableClock(AuthApiTests.TEST_NOW);
    }

    static class Gate {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        UUID publicationApiId;

        // 固定执行交错点，超时即失败，禁止依赖调度运气。
        void pause() {
            reached.countDown();
            await(resume);
        }

        // 主线程等待服务请求到达预定位置。
        void awaitReached() {
            await(reached);
        }

        // 所有同步等待都有上限，失败时保留线程中断状态。
        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(20, TimeUnit.SECONDS)) {
                    throw new AssertionError("concurrent request did not reach synchronization point");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }
    }

    // 仅在测试上下文安装一次注入器，生产配置没有任何故障入口。
    @Bean
    static BeanPostProcessor accountStateFaults() {
        return new BeanPostProcessor() {
            @Override
            // 在初始化时创建固定代理，避免请求执行期间更改存根。
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof PlatformUserDetailsService users) {
                    return mock(PlatformUserDetailsService.class,
                            withSettings().spiedInstance(users).defaultAnswer(AccountStatusTestFaults::credentials));
                }
                if (bean instanceof JdbcTemplate jdbc) {
                    return mock(JdbcTemplate.class,
                            withSettings().spiedInstance(jdbc).defaultAnswer(AccountStatusTestFaults::database));
                }
                return bean;
            }

            @Override
            // 待事务管理器完成初始化后安装一次故障监听器。
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ConfigurableTransactionManager manager) {
                    manager.addListener(new TransactionExecutionListener() {
                        @Override
                        // 在开启管理事务前模拟失败或暂停请求。
                        public void beforeBegin(TransactionExecution transaction) {
                            if (isManagement(transaction)) {
                                if (marker().equals("begin")) {
                                    throw new CannotCreateTransactionException("test begin failure");
                                }
                                if (marker().equals("before-management")) {
                                    gate.pause();
                                }
                            }
                        }

                        @Override
                        // 已提交后模拟确认丢失，或让客户端在响应前断开。
                        public void afterCommit(TransactionExecution transaction, Throwable failure) {
                            if (isManagement(transaction) && failure == null && marker().equals("commit")) {
                                throw new TransactionSystemException("test commit confirmation lost");
                            }
                            if (isManagement(transaction) && failure == null && marker().equals("response-lost")) {
                                gate.pause();
                            }
                        }

                        @Override
                        // 固定草稿尚未提交时的核对读取交错。
                        public void beforeCommit(TransactionExecution transaction) {
                            if (("api-draft-create".equals(transaction.getTransactionName())
                                    || "api-draft-update".equals(transaction.getTransactionName())
                                    || "api-draft-publish".equals(transaction.getTransactionName())
                                    || "api-working-draft-create".equals(transaction.getTransactionName())
                                    || "api-working-draft-update".equals(transaction.getTransactionName())
                                    || "api-working-draft-publish".equals(transaction.getTransactionName()))
                                    && marker().equals("draft-before-commit")) gate.pause();
                        }
                    });
                }
                return bean;
            }
        };
    }

    // 仅管理事务允许注入提交和开启故障。
    private static boolean isManagement(TransactionExecution transaction) {
        return "account-status".equals(transaction.getTransactionName())
                || "account-creation".equals(transaction.getTransactionName())
                || "password-change".equals(transaction.getTransactionName())
                || "account-role".equals(transaction.getTransactionName())
                || "api-draft-create".equals(transaction.getTransactionName())
                || "api-draft-update".equals(transaction.getTransactionName())
                || "api-draft-publish".equals(transaction.getTransactionName())
                || "api-working-draft-create".equals(transaction.getTransactionName())
                || "api-working-draft-update".equals(transaction.getTransactionName())
                || "api-working-draft-publish".equals(transaction.getTransactionName())
                || "api-key-create".equals(transaction.getTransactionName())
                || "api-key-revoke".equals(transaction.getTransactionName());
    }

    // 从当前 HTTP 请求读取标记，不影响其他并发请求。
    static String marker() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? java.util.Objects.toString(attributes.getRequest().getHeader(HEADER), "") : "";
    }

    // 在最终复查前后暂停，或只使本次最终复查读取失败。
    private static Object credentials(InvocationOnMock invocation) throws Throwable {
        if (invocation.getMethod().getName().equals("replacePasswordHashIfUnchanged")) {
            if (marker().startsWith("upgrade-before")) gate.pause();
            return invocation.callRealMethod();
        }
        if (invocation.getMethod().getName().equals("isAuthenticationCurrent")) {
            if (marker().equals("final-fail")) {
                throw new DataAccessResourceFailureException("test final authentication read failed");
            }
            if (marker().equals("final-before") || marker().equals("upgrade-after")) {
                gate.pause();
            }
            Object result = invocation.callRealMethod();
            if (marker().equals("final-after")) {
                gate.pause();
            }
            return result;
        }
        return invocation.callRealMethod();
    }

    // 只注入指定 SQL 阶段，其他数据库和会话操作继续使用真实 PostgreSQL。
    private static Object database(InvocationOnMock invocation) throws Throwable {
        if (ApiWorkingDraftTestFaults.handles(invocation)) return ApiWorkingDraftTestFaults.database(invocation);
        if (invocation.getArguments().length > 0 && invocation.getArgument(0) instanceof String sql) {
            if (sql.startsWith("UPDATE api_key") && marker().startsWith("key-revoke-after-write")) {
                Object result = invocation.callRealMethod();
                if (marker().contains("paused")) gate.pause();
                if (marker().endsWith("fail")) throw new DataAccessResourceFailureException("test failure after real Key update");
                return result;
            }
            if (sql.startsWith("INSERT INTO api_config_version") && invocation.getMethod().isVarArgs()
                    && (marker().equals("draft-publish-after-write-paused")
                    || marker().equals("draft-publish-after-write-paused-fail"))) {
                Object result = invocation.callRealMethod();
                gate.publicationApiId = (UUID) ((Object[]) invocation.getRawArguments()[1])[0];
                gate.pause();
                if (marker().equals("draft-publish-after-write-paused-fail")) {
                    throw new DataAccessResourceFailureException("test failure after paused publication insert");
                }
                return result;
            }
            if (marker().equals("draft-publish-after-identity") && sql.startsWith("INSERT INTO platform_api")
                    || marker().equals("draft-publish-after-reference-check")
                    && sql.startsWith("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE")) {
                invocation.callRealMethod();
                throw new DataAccessResourceFailureException("test failure after real API identity write or reference check");
            }
            if (marker().equals("draft-publish-after-write") && sql.startsWith("INSERT INTO api_config_version")) {
                invocation.callRealMethod();
                throw new DataAccessResourceFailureException("test failure after real publication insert");
            }
            if (marker().equals("draft-update-after-write") && sql.startsWith("UPDATE api_draft")) {
                invocation.callRealMethod();
                throw new DataAccessResourceFailureException("test failure after real draft update");
            }
            if (marker().equals("hold-management-lock") && invocation.getMethod().getName().equals("queryForList")
                    && sql.contains("pg_advisory_xact_lock")) {
                Object result = invocation.callRealMethod();
                gate.pause();
                return result;
            }
            if (marker().equals("write") && (sql.contains("UPDATE platform_user SET enabled")
                    || sql.contains("UPDATE platform_user SET password_hash")
                    || sql.contains("UPDATE platform_user SET role"))
                    || marker().equals("state-read") && sql.contains("SELECT EXISTS (SELECT FROM platform_user")
                    || marker().equals("list-read") && sql.contains("FROM platform_user ORDER BY id")
                    || marker().equals("draft-list-read") && sql.contains("FROM api_draft")
                    || marker().equals("publication-read") && sql.contains("LEFT JOIN api_config_version")
                    || marker().equals("key-read") && sql.contains("FROM api_key")
                    || marker().equals("locked-read") && (sql.contains("role = 'ADMIN'")
                    || sql.contains("SELECT password_hash FROM platform_user"))) {
                throw new DataAccessResourceFailureException("test account database failure");
            }
        }
        return invocation.callRealMethod();
    }
}
