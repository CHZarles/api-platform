package platform.api.draft;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import platform.identity.auth.SessionPrincipal;
import platform.identity.user.ManagementAuthority;
import tools.jackson.databind.ObjectMapper;
import static platform.api.draft.DraftModels.*;

@Service
class ApiDraftService {
    enum Failure { ID_EXISTS, ROLLED_BACK, OUTCOME_UNKNOWN }
    record Result(DraftDetail detail, Failure failure) { }
    enum UpdateFailure { NOT_FOUND, CONFLICT, REVISION_LIMIT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface UpdateResult permits Updated, UpdateRejected { }
    record Updated(EditableDraftDetail detail) implements UpdateResult { }
    record UpdateRejected(UpdateFailure failure) implements UpdateResult { }
    private final EntityManager entities;
    private final JdbcTemplate jdbc;
    private final ManagementAuthority authority;
    private final ObjectMapper mapper;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final TransactionTemplate updates;

    // 主数据源上的 JDBC 权限检查与 JPA 插入共用同一物理事务。
    ApiDraftService(EntityManager entities, JdbcTemplate jdbc, ManagementAuthority authority,
                    ObjectMapper mapper, PlatformTransactionManager manager) {
        this.entities = entities;
        this.jdbc = jdbc;
        this.authority = authority;
        this.mapper = mapper;
        writes = new TransactionTemplate(manager);
        writes.setName("api-draft-create");
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        writes.setTimeout(5);
        reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setName("api-draft-read");
        updates = new TransactionTemplate(manager);
        updates.setName("api-draft-update");
        updates.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        updates.setTimeout(5);
    }

    // 只执行插入，事务完成后才把详情作为成功结果返回。
    Result create(SessionPrincipal actor, Instant expiresAt, CreateDraft command) {
        try {
            return writes.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    var draft = new ApiDraft(command, mapper);
                    entities.persist(draft);
                    entities.flush();
                    return new Result(draft.detail(mapper), null);
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new Result(null, isIdConflict(failure) ? Failure.ID_EXISTS : Failure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new Result(null, Failure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new Result(null, Failure.OUTCOME_UNKNOWN);
        }
    }

    // 列表只查询编号和名称，第 51 项用于判断下一页。
    DraftPage list(UUID after) {
        return reads.execute(status -> {
            var items = after == null
                    ? jdbc.query("SELECT id, name FROM api_draft ORDER BY id LIMIT 51", (row, index) ->
                            new DraftSummary(row.getObject("id", UUID.class), row.getString("name"), "DRAFT"))
                    : jdbc.query("SELECT id, name FROM api_draft WHERE id > ? ORDER BY id LIMIT 51", (row, index) ->
                            new DraftSummary(row.getObject("id", UUID.class), row.getString("name"), "DRAFT"), after);
            return new DraftPage(java.util.List.copyOf(items.subList(0, Math.min(50, items.size()))),
                    items.size() > 50 ? items.get(49).id() : null);
        });
    }

    // 按稳定编号直接读取，不依赖列表游标。
    DraftDetail find(UUID id) {
        return reads.execute(status -> {
            ApiDraft draft = entities.find(ApiDraft.class, id);
            return draft == null ? null : draft.detail(mapper);
        });
    }

    // 编辑基线在一次主库读取中取得内容和修订。
    EditableDraftDetail findEditable(UUID id) {
        return reads.execute(status -> {
            ApiDraft draft = entities.find(ApiDraft.class, id);
            return draft == null ? null : new EditableDraftDetail(draft.detail(mapper), draft.revision());
        });
    }

    // 管理锁内复核权限并替换整份配置，提交确认之后才返回成功。
    UpdateResult update(SessionPrincipal actor, Instant expiresAt, UUID id, UpdateDraft command) {
        try {
            return updates.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    ApiDraft current = entities.find(ApiDraft.class, id);
                    if (current == null) return new UpdateRejected(UpdateFailure.NOT_FOUND);
                    if (current.revision() != command.revision()) return new UpdateRejected(UpdateFailure.CONFLICT);
                    if (current.revision() == 9007199254740991L) return new UpdateRejected(UpdateFailure.REVISION_LIMIT);
                    var content = command.content();
                    int changed = jdbc.update("UPDATE api_draft SET name=?, description=?, method=?, upstream_base_url=?, "
                                    + "upstream_path=?, input_fields_json=?, upstream_auth=?, timeout_seconds=?, request_example=?, "
                                    + "response_example=?, revision=revision+1 WHERE id=? AND revision=? AND revision<9007199254740991",
                            content.name(), content.description(), content.method(), content.upstreamBaseUrl(), content.upstreamPath(),
                            content.inputFields() == null ? null : mapper.writeValueAsString(content.inputFields()), content.upstreamAuth(),
                            content.timeoutSeconds(), content.requestExample(), content.responseExample(), id, command.revision());
                    if (changed == 0) {
                        var revisions = jdbc.query("SELECT revision FROM api_draft WHERE id=?",
                                (row, index) -> row.getLong("revision"), id);
                        return new UpdateRejected(revisions.isEmpty() ? UpdateFailure.NOT_FOUND
                                : revisions.getFirst() != command.revision() ? UpdateFailure.CONFLICT : UpdateFailure.REVISION_LIMIT);
                    }
                    return new Updated(new EditableDraftDetail(content.detail(id), command.revision() + 1));
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new UpdateRejected(UpdateFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new UpdateRejected(UpdateFailure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new UpdateRejected(UpdateFailure.OUTCOME_UNKNOWN);
        }
    }

    // 只把主键唯一约束视为编号冲突。
    private static boolean isIdConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && "pk_api_draft".equalsIgnoreCase(violation.getConstraintName())) return true;
        }
        return false;
    }
}
