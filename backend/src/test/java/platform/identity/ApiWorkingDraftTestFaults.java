package platform.identity;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

// 复用既有 JDBC 测试代理，避免多个代理互相包装并重复触发同一写入。
final class ApiWorkingDraftTestFaults {
    static final String HEADER = "X-Test-Working-Draft-Fault";
    private static final ConcurrentHashMap<String, AtomicInteger> HITS = new ConcurrentHashMap<>();
    static volatile Gate gate;

    enum Step {
        SOURCE_INSERT("INSERT INTO api_draft"), SLOT_INSERT("INSERT INTO api_working_draft"),
        SOURCE_UPDATE("UPDATE api_draft"), VERSION_INSERT("INSERT INTO api_config_version"),
        POINTER_UPDATE("UPDATE platform_api SET current_version_number"),
        SLOT_DELETE("DELETE FROM api_working_draft"),
        REFERENCE_CHECK("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE"),
        UNPUBLISH("UPDATE platform_api SET status="), AUTHORITY_UPDATE("UPDATE platform_user SET");

        final String prefix;

        // 注入点只描述本次验收需要观察的真实持久化步骤。
        Step(String prefix) { this.prefix = prefix; }
    }

    // 测试夹具没有应用实例，也不能通过生产配置启用。
    private ApiWorkingDraftTestFaults() { }

    // 每个用例清空计数，命中证明不会继承上个用例的结果。
    static void reset() { HITS.clear(); gate = null; }

    // 获取发生在真实数据库调用之后的命中次数。
    static int hits(String marker) { return HITS.getOrDefault(marker, new AtomicInteger()).get(); }

    // 创建本次交错的唯一同步点。
    static Gate pause() { gate = new Gate(); return gate; }

    static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        volatile int holderPid;

        // 主线程只在持锁请求到达后才发送竞争请求。
        void awaitEntered() throws InterruptedException {
            if (!entered.await(10, TimeUnit.SECONDS)) throw new AssertionError("working draft gate not reached");
        }

        // 清理路径也可重复释放，避免失败留下阻塞请求。
        void release() { released.countDown(); }

        // 数据库 PID 来自当前事务连接，等待方必须由 PostgreSQL 证明。
        void block(JdbcTemplate jdbc) {
            holderPid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            entered.countDown();
            try {
                if (!released.await(15, TimeUnit.SECONDS)) throw new AssertionError("working draft gate not released");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError("working draft gate interrupted", failure);
            }
        }
    }

    // 只认带专属请求头的 JDBC 外层调用，内部重载不重复执行注入。
    static boolean handles(InvocationOnMock invocation) {
        if (marker().isEmpty() || invocation.getArguments().length == 0
                || !(invocation.getArgument(0) instanceof String sql)) return false;
        String method = invocation.getMethod().getName();
        if (marker().equals("hold-lock")) return method.equals("queryForList") && sql.contains("pg_advisory_xact_lock");
        if (marker().equals("pause-admission")) return method.equals("query") && invocation.getMethod().isVarArgs()
                && sql.contains("SELECT a.api_id, v.version_number, v.method,");
        if (marker().equals("read-fail")) return method.equals("query") && sql.contains("api_draft");
        int separator = marker().indexOf(':');
        if (separator < 0) return false;
        Step step = Step.valueOf(marker().substring(separator + 1));
        return sql.stripLeading().startsWith(step.prefix)
                && (step == Step.REFERENCE_CHECK ? method.equals("execute")
                : step == Step.AUTHORITY_UPDATE ? (method.equals("update") || method.equals("queryForObject"))
                        && invocation.getMethod().isVarArgs()
                : method.equals("update") && invocation.getMethod().isVarArgs());
    }

    // 所有写故障先完成一次真实 SQL；返回错误行数也必须使实际修改整体回滚。
    static Object database(InvocationOnMock invocation) throws Throwable {
        String marker = marker();
        if (marker.equals("read-fail")) {
            HITS.computeIfAbsent(marker, ignored -> new AtomicInteger()).incrementAndGet();
            throw new DataAccessResourceFailureException("test working source read failure");
        }
        Object result = invocation.callRealMethod();
        if (marker.equals("pause-admission")) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                // 受理已经绑定版本但尚未释放管理锁时暂停。
                @Override public void beforeCommit(boolean readOnly) { gate.block((JdbcTemplate) invocation.getMock()); }
            });
            return result;
        }
        if (marker.equals("hold-lock")) {
            gate.block((JdbcTemplate) invocation.getMock());
            return result;
        }
        if (result instanceof Integer changed && changed != 1) throw new AssertionError("fault did not follow one real row write");
        HITS.computeIfAbsent(marker, ignored -> new AtomicInteger()).incrementAndGet();
        String mode = marker.substring(0, marker.indexOf(':'));
        return switch (mode) {
            case "rollback" -> throw new DataAccessResourceFailureException("test failure after real working draft write");
            case "zero" -> 0;
            case "two" -> 2;
            case "pause" -> { gate.block((JdbcTemplate) invocation.getMock()); yield result; }
            default -> throw new AssertionError("unknown working draft test mode");
        };
    }

    // 并发 HTTP 请求各自持有标记，普通数据库读取不会继承故障。
    private static String marker() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? java.util.Objects.toString(attributes.getRequest().getHeader(HEADER), "") : "";
    }
}
