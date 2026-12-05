package platform.identity;

import java.net.http.HttpRequest;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

enum SessionFault {
    READ("findById", "测试会话读取失败"),
    READ_TRANSACTION("findById", "测试无法开启读取事务"),
    SAVE("save", "测试会话保存失败"),
    DELETE("deleteById", "测试会话删除结果未确认"),
    DELETE_CONFIRMATION("deleteById", "测试会话删除结果未确认");

    private static final String HEADER = "X-Test-Session-Fault";
    private final String method;
    private final String message;

    SessionFault(String method, String message) {
        this.method = method;
        this.message = message;
    }

    HttpRequest mark(HttpRequest.Builder request) {
        return request.header(HEADER, name()).build();
    }

    RuntimeException exception() {
        return this == READ_TRANSACTION ? new CannotCreateTransactionException(message)
                : new DataAccessResourceFailureException(message);
    }

    private static Object invoke(InvocationOnMock invocation) throws Throwable {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            String marker = request.getHeader(HEADER);
            if (marker != null && request.getAttribute(HEADER) == null) {
                SessionFault fault = valueOf(marker);
                if (fault.method.equals(invocation.getMethod().getName())) {
                    request.setAttribute(HEADER, true);
                    if (fault == DELETE_CONFIRMATION) {
                        invocation.callRealMethod();
                    }
                    throw fault.exception();
                }
            }
        }
        return invocation.callRealMethod();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean
        static BeanPostProcessor sessionFaultInjector() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof JdbcIndexedSessionRepository repository) {
                        return mock(JdbcIndexedSessionRepository.class,
                                withSettings().spiedInstance(repository).defaultAnswer(SessionFault::invoke));
                    }
                    return bean;
                }
            };
        }
    }
}
