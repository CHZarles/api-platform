package platform.identity;

import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

@TestConfiguration(proxyBeanMethods = false)
class ApiUnpublicationTestFaults {
    static final String HEADER = "X-Test-Unpublish-Fault";
    static volatile Gate gate;

    // 同步点限定在本用例显式标记的 HTTP 请求。
    static Gate pause() {
        var created = new Gate();
        gate = created;
        return created;
    }

    static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        int holderPid;
        final AtomicInteger archiveUpdates = new AtomicInteger();

        // 只有收到持锁事务的同步信号后，测试才启动竞争请求。
        void waitUntilEntered() throws InterruptedException {
            if (!entered.await(10, TimeUnit.SECONDS)) throw new AssertionError("unpublish synchronization point timed out");
        }

        // 释放本用例暂停的请求。
        void release() { released.countDown(); }

        // 从当前事务连接识别阻塞方，供另一个连接核对 pg_blocking_pids。
        private void block(JdbcTemplate jdbc) {
            holderPid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            block();
        }

        // 提交后暂停响应，等待客户端断开。
        private void block() {
            entered.countDown();
            try {
                if (!released.await(15, TimeUnit.SECONDS)) throw new AssertionError("unpublish synchronization point was not released");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError("unpublish synchronization interrupted", failure);
            }
        }
    }

    // 测试请求仅在真实 JDBC 和事务确认边界触发故障。
    @Bean
    static BeanPostProcessor unpublishFaults() {
        return new BeanPostProcessor() {
            // 仅替换测试上下文的数据访问对象，未标记调用继续走真实数据库。
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof JdbcTemplate jdbc) {
                    return mock(JdbcTemplate.class,
                            withSettings().spiedInstance(jdbc).defaultAnswer(ApiUnpublicationTestFaults::database));
                }
                return bean;
            }

            // 在命名事务真实提交后注入确认丢失或暂停 HTTP 响应。
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ConfigurableTransactionManager manager) {
                    manager.addListener(new TransactionExecutionListener() {
                        // 下架和归档分别匹配各自的故障标记。
                        @Override
                        public void afterCommit(TransactionExecution transaction, Throwable failure) {
                            if (failure != null) return;
                            String name = transaction.getTransactionName();
                            if (lifecycleFault(name, "commit")) throw new TransactionSystemException("test lifecycle confirmation failed");
                            if (lifecycleFault(name, "lost-response")) gate.block();
                        }
                    });
                }
                return bean;
            }
        };
    }

    // 写入故障在真实 UPDATE 后注入，读取故障在执行查询前注入。
    private static Object database(InvocationOnMock invocation) throws Throwable {
        if (invocation.getArguments().length > 0 && invocation.getArgument(0) instanceof String sql) {
            if ("pause-lock".equals(marker()) && sql.contains("pg_advisory_xact_lock(348345, 1)")) {
                gate.block((JdbcTemplate) invocation.getMock());
            }
            if ("read".equals(marker()) && sql.contains("FROM platform_api a JOIN api_config_version v")) {
                throw new DataAccessResourceFailureException("test admin state read failed");
            }
            if (invocation.getMethod().isVarArgs() && sql.startsWith("UPDATE platform_api SET status=")) {
                String name = TransactionSynchronizationManager.getCurrentTransactionName();
                Object result = invocation.callRealMethod();
                if (lifecycleFault(name, "update")) {
                    if (!Integer.valueOf(1).equals(result)) throw new AssertionError("expected one updated API");
                    throw new DataAccessResourceFailureException("test rollback after lifecycle update");
                }
                if ("api-unpublish".equals(name) && "pause-unpublish".equals(marker())) gate.block((JdbcTemplate) invocation.getMock());
                if ("api-archive".equals(name) && ("count-archive".equals(marker()) || "pause-archive".equals(marker()))) {
                    gate.archiveUpdates.incrementAndGet();
                    if ("pause-archive".equals(marker())) gate.block((JdbcTemplate) invocation.getMock());
                }
                return result;
            }
            if ("pause-admission".equals(marker()) && sql.startsWith("SELECT a.api_id, v.version_number, v.method,")) {
                Object result = invocation.callRealMethod();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    // 在输入校验与版本绑定完成后、事务提交前暂停。
                    @Override public void beforeCommit(boolean readOnly) { gate.block((JdbcTemplate) invocation.getMock()); }
                });
                return result;
            }
            if ("visibility-read".equals(marker()) && sql.contains("JOIN api_config_version v")) {
                throw new DataAccessResourceFailureException("test visible version read failed");
            }
        }
        return invocation.callRealMethod();
    }

    // 原下架故障标记保持不变，归档标记只匹配归档事务。
    private static boolean lifecycleFault(String name, String fault) {
        return ("api-unpublish".equals(name) && fault.equals(marker()))
                || ("api-archive".equals(name) && ("archive-" + fault).equals(marker()));
    }

    // 同时请求的其他客户端不继承本请求的故障标记。
    private static String marker() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? java.util.Objects.toString(attributes.getRequest().getHeader(HEADER), "") : "";
    }
}
