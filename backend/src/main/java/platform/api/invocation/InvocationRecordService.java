package platform.api.invocation;

import jakarta.persistence.EntityManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import static platform.api.invocation.InvocationModels.*;

@Service
class InvocationRecordService {
    private static final Logger LOGGER = LoggerFactory.getLogger(InvocationRecordService.class);
    private final EntityManager entities;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate finishes;
    private final TransactionTemplate reads;

    // 初始插入沿用受理事务，完成和查询各自拥有独立的短事务。
    InvocationRecordService(EntityManager entities, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.entities = entities;
        this.jdbc = jdbc;
        finishes = transaction(manager, "invocation-record-finish");
        reads = transaction(manager, "invocation-record-read");
        reads.setReadOnly(true);
    }

    // 固定主库隔离级别和超时，不跨网络执行持有事务。
    private static TransactionTemplate transaction(PlatformTransactionManager manager, String name) {
        var transaction = new TransactionTemplate(manager);
        transaction.setName(name);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        return transaction;
    }

    // 强制新建并立即检查约束，不把初始实体留给后续事务更新。
    void start(RecordStart start, long ownerId, UUID apiId, int versionNumber) {
        var record = new InvocationRecord(start, ownerId, apiId, versionNumber);
        entities.persist(record);
        entities.flush();
        entities.detach(record);
    }

    // 只尝试完成一次；即使提交确认丢失也保留已形成的调用结果。
    void finish(UUID id, RecordResult result) {
        String reason;
        try {
            int rows = finishes.execute(status -> jdbc.update("""
                    UPDATE api_invocation_record
                    SET state = 'COMPLETED', http_status = ?, response_source = ?, duration_ms = ?,
                        error_code = ?, upstream_attempted = ?
                    WHERE id = ? AND state = 'UNCONFIRMED'
                    """, result.httpStatus(), result.responseSource().name(), result.durationMs(),
                    result.errorCode() == null ? null : result.errorCode().name(), result.upstreamAttempted(), id));
            if (rows == 1) return;
            reason = "row_count";
        } catch (TransactionException failure) {
            reason = "transaction";
        } catch (RuntimeException failure) {
            reason = "storage";
        }
        LOGGER.error("INVOCATION_RECORD_WRITE_FAILED request_id={} stage=finish reason={}", id, reason);
    }

    // 归属条件不可省略，严格按时间和编号翻页，多取一行判断是否还有下一页。
    InvocationRecordPage listOwn(long ownerId, RecordCursor cursor) {
        return reads.execute(status -> {
            String sql = """
                    SELECT id, owner_id, api_id, version_number, started_at, state,
                           http_status, response_source, duration_ms, error_code, upstream_attempted
                    FROM api_invocation_record
                    WHERE owner_id = ?
                    """ + (cursor == null ? "" : " AND (started_at, id) < (?, ?)")
                    + " ORDER BY started_at DESC, id DESC LIMIT 51";
            Object[] parameters = cursor == null ? new Object[]{ownerId}
                    : new Object[]{ownerId, Timestamp.from(cursor.startedAt()), cursor.id()};
            var rows = jdbc.query(sql, (row, index) -> view(row), parameters);
            if (rows.size() <= 50) return new InvocationRecordPage(rows, null);
            var last = rows.get(49);
            return new InvocationRecordPage(List.copyOf(rows.subList(0, 50)), new RecordCursor(last.startedAt(), last.id()));
        });
    }

    // 只从历史记录投影白名单列，保留所有可空结果，不联查当前配置。
    private static InvocationRecordView view(ResultSet row) throws SQLException {
        String source = row.getString("response_source");
        String error = row.getString("error_code");
        var view = new InvocationRecordView(row.getObject("id", UUID.class), row.getTimestamp("started_at").toInstant(),
                row.getString("owner_id"), row.getObject("api_id", UUID.class), row.getInt("version_number"),
                RecordState.valueOf(row.getString("state")), row.getObject("http_status", Integer.class),
                source == null ? null : ResponseSource.valueOf(source), row.getObject("duration_ms", Long.class),
                error == null ? null : RecordError.valueOf(error), row.getObject("upstream_attempted", Boolean.class));
        if (!view.validResult()) throw new IllegalArgumentException("Invalid invocation record");
        return view;
    }
}
