package platform.api.draft;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import platform.api.UpstreamTokenCodec;
import platform.api.UpstreamTokenCodec.CredentialFailure;
import platform.api.UpstreamTokenCodec.DraftBinding;
import platform.api.UpstreamTokenCodec.VersionBinding;
import platform.identity.auth.SessionPrincipal;
import platform.identity.user.ManagementAuthority;
import platform.identity.auth.web.ErrorResponses.FieldError;
import tools.jackson.databind.ObjectMapper;
import static platform.api.draft.DraftModels.*;

@Service
class ApiDraftService {
    enum Failure { ID_EXISTS, ROLLED_BACK, OUTCOME_UNKNOWN }
    record Result(DraftDetail detail, Failure failure) { }
    enum UpdateFailure { NOT_FOUND, ALREADY_PUBLISHED, CONFLICT, REVISION_LIMIT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface UpdateResult permits Updated, UpdateRejected { }
    record Updated(EditableDraftDetail detail) implements UpdateResult { }
    record UpdateRejected(UpdateFailure failure) implements UpdateResult { }
    enum PublishFailure { NOT_FOUND, CONFLICT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface PublishResult permits Published, InvalidContent, PublishRejected { }
    record Published(PublishedVersion version) implements PublishResult { }
    record InvalidContent(List<FieldError> errors) implements PublishResult { }
    record PublishRejected(PublishFailure failure) implements PublishResult { }
    record PublicationRead(boolean sourceExists, PublishedVersion version) { }
    enum LifecycleFailure { NOT_FOUND, NOT_UNPUBLISHED, ARCHIVED, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface LifecycleResult permits LifecycleCompleted, LifecycleRejected { }
    record LifecycleCompleted(AdminApiState state) implements LifecycleResult { }
    record LifecycleRejected(LifecycleFailure failure) implements LifecycleResult { }
    enum LifecycleCommand {
        UNPUBLISH(ApiStatus.PUBLISHED, ApiStatus.UNPUBLISHED, LifecycleFailure.ARCHIVED),
        ARCHIVE(ApiStatus.UNPUBLISHED, ApiStatus.ARCHIVED, LifecycleFailure.NOT_UNPUBLISHED);

        private final ApiStatus source;
        private final ApiStatus target;
        private final LifecycleFailure conflict;

        // 每个命令只接受一个起始状态，已达目标可直接重放。
        LifecycleCommand(ApiStatus source, ApiStatus target, LifecycleFailure conflict) {
            this.source = source;
            this.target = target;
            this.conflict = conflict;
        }
    }
    private final EntityManager entities;
    private final JdbcTemplate jdbc;
    private final ManagementAuthority authority;
    private final ObjectMapper mapper;
    private final UpstreamTokenCodec tokens;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final TransactionTemplate updates;
    private final TransactionTemplate publications;
    private final TransactionTemplate unpublications;
    private final TransactionTemplate archives;

    // 主数据源上的 JDBC 权限检查与 JPA 插入共用同一物理事务。
    ApiDraftService(EntityManager entities, JdbcTemplate jdbc, ManagementAuthority authority,
                    ObjectMapper mapper, UpstreamTokenCodec tokens, PlatformTransactionManager manager) {
        this.entities = entities;
        this.jdbc = jdbc;
        this.authority = authority;
        this.mapper = mapper;
        this.tokens = tokens;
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
        publications = new TransactionTemplate(manager);
        publications.setName("api-draft-publish");
        publications.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        publications.setTimeout(5);
        unpublications = new TransactionTemplate(manager);
        unpublications.setName("api-unpublish");
        unpublications.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        unpublications.setTimeout(5);
        archives = new TransactionTemplate(manager, unpublications);
        archives.setName("api-archive");
    }

    // 只执行插入，事务完成后才把详情作为成功结果返回。
    Result create(SessionPrincipal actor, Instant expiresAt, CreateDraft command) {
        try {
            return writes.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM api_draft WHERE id=?)",
                            Boolean.class, command.id()))) return new Result(null, Failure.ID_EXISTS);
                    byte[] ciphertext = DraftCredentials.save(tokens, command.id(), command.content().upstreamAuth(),
                            command.replacement(), null);
                    var draft = new ApiDraft(command, ciphertext, mapper);
                    entities.persist(draft);
                    entities.flush();
                    return new Result(draft.detail(mapper), null);
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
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
                    ? jdbc.query("SELECT id, name FROM api_draft WHERE owner_api_id IS NULL AND base_version_number IS NULL ORDER BY id LIMIT 51", (row, index) ->
                            new DraftSummary(row.getObject("id", UUID.class), row.getString("name"), "DRAFT"))
                    : jdbc.query("SELECT id, name FROM api_draft WHERE owner_api_id IS NULL AND base_version_number IS NULL AND id > ? ORDER BY id LIMIT 51", (row, index) ->
                            new DraftSummary(row.getObject("id", UUID.class), row.getString("name"), "DRAFT"), after);
            return new DraftPage(java.util.List.copyOf(items.subList(0, Math.min(50, items.size()))),
                    items.size() > 50 ? items.get(49).id() : null);
        });
    }

    // 按稳定编号直接读取，不依赖列表游标。
    DraftDetail find(UUID id) {
        return reads.execute(status -> {
            ApiDraft draft = entities.find(ApiDraft.class, id);
            return draft == null || !draft.initialSource() ? null : draft.detail(mapper);
        });
    }

    // 编辑基线在一次主库读取中取得内容和修订。
    EditableDraftDetail findEditable(UUID id) {
        return reads.execute(status -> {
            ApiDraft draft = entities.find(ApiDraft.class, id);
            return draft == null || !draft.initialSource() ? null : new EditableDraftDetail(draft.detail(mapper), draft.revision());
        });
    }

    // 管理锁内复核权限并替换整份配置，提交确认之后才返回成功。
    UpdateResult update(SessionPrincipal actor, Instant expiresAt, UUID id, UpdateDraft command) {
        try {
            return updates.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    ApiDraft current = entities.find(ApiDraft.class, id);
                    if (current == null || !current.initialSource()) return new UpdateRejected(UpdateFailure.NOT_FOUND);
                    if (hasPublication(id)) return new UpdateRejected(UpdateFailure.ALREADY_PUBLISHED);
                    if (current.revision() != command.revision()) return new UpdateRejected(UpdateFailure.CONFLICT);
                    if (current.revision() == 9007199254740991L) return new UpdateRejected(UpdateFailure.REVISION_LIMIT);
                    var content = command.content();
                    byte[] ciphertext = DraftCredentials.save(tokens, id, content.upstreamAuth(), command.replacement(), current.ciphertext());
                    int changed = jdbc.update("UPDATE api_draft SET name=?, description=?, method=?, upstream_base_url=?, "
                                    + "upstream_path=?, input_fields_json=?, upstream_auth=?, upstream_token_ciphertext=?, timeout_seconds=?, request_example=?, "
                                    + "response_example=?, revision=revision+1 WHERE id=? AND revision=? AND revision<9007199254740991"
                                    + " AND owner_api_id IS NULL AND base_version_number IS NULL"
                                    + " AND NOT EXISTS (SELECT 1 FROM api_config_version WHERE source_draft_id=api_draft.id)",
                            content.name(), content.description(), content.method(), content.upstreamBaseUrl(), content.upstreamPath(),
                            content.inputFields() == null ? null : mapper.writeValueAsString(content.inputFields()), content.upstreamAuth(),
                            ciphertext, content.timeoutSeconds(), content.requestExample(), content.responseExample(), id, command.revision());
                    if (changed == 0) {
                        var revisions = jdbc.query("SELECT revision FROM api_draft WHERE id=?",
                                (row, index) -> row.getLong("revision"), id);
                        return new UpdateRejected(revisions.isEmpty() ? UpdateFailure.NOT_FOUND
                                : hasPublication(id) ? UpdateFailure.ALREADY_PUBLISHED
                                : revisions.getFirst() != command.revision() ? UpdateFailure.CONFLICT : UpdateFailure.REVISION_LIMIT);
                    }
                    var saved = content.withTokenConfigured(DraftCredentials.configured(content.upstreamAuth(), ciphertext));
                    return new Updated(new EditableDraftDetail(saved.detail(id), command.revision() + 1));
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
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

    // 同一管理锁内先返回已有快照，否则原子插入 API 主体及首次版本。
    PublishResult publish(SessionPrincipal actor, Instant expiresAt, UUID id, PublishCommand command) {
        try {
            return publications.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    ApiDraft draft = entities.find(ApiDraft.class, id);
                    if (draft == null || !draft.initialSource()) return new PublishRejected(PublishFailure.NOT_FOUND);
                    var existing = jdbc.query("SELECT * FROM api_config_version WHERE source_draft_id=?",
                            (row, index) -> version(row), id);
                    if (!existing.isEmpty()) return new Published(existing.getFirst());
                    if (draft.revision() != command.revision()) return new PublishRejected(PublishFailure.CONFLICT);
                    var errors = new ArrayList<FieldError>();
                    var content = DraftValidation.forPublication(draft.content(mapper), errors);
                    if (!errors.isEmpty()) return new InvalidContent(List.copyOf(errors));
                    var version = new PublishedVersion(UUID.randomUUID(), 1, id, draft.revision(), content);
                    byte[] ciphertext = tokens.rebind(new DraftBinding(id),
                            new VersionBinding(version.apiId(), version.versionNumber()), draft.ciphertext());
                    requireOneRow(jdbc.update("INSERT INTO platform_api (api_id,current_version_number,status) VALUES (?,?,'PUBLISHED')",
                            version.apiId(), version.versionNumber()));
                    requireOneRow(jdbc.update("INSERT INTO api_config_version (api_id,version_number,source_draft_id,source_revision,"
                                    + "name,description,method,upstream_base_url,upstream_path,input_fields_json,upstream_auth,"
                                    + "upstream_token_ciphertext,timeout_seconds,timeout_defaulted,request_example,response_example) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            version.apiId(), version.versionNumber(), id, version.sourceRevision(), content.name(),
                            content.description(), content.method(), content.upstreamBaseUrl(), content.upstreamPath(),
                            mapper.writeValueAsString(content.inputFields()), content.upstreamAuth(), ciphertext, content.timeoutSeconds(),
                            content.timeoutDefaulted(), content.requestExample(), content.responseExample()));
                    jdbc.execute("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE");
                    return new Published(version);
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new PublishRejected(PublishFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new PublishRejected(PublishFailure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new PublishRejected(PublishFailure.OUTCOME_UNKNOWN);
        }
    }

    // 一次主库快照区分无来源、尚无版本和完整版本，读取故障由控制器独立映射。
    PublicationRead findPublication(UUID id) {
        return reads.execute(status -> {
            var results = jdbc.query("SELECT v.* FROM api_draft d LEFT JOIN api_config_version v ON v.source_draft_id=d.id WHERE d.id=?"
                            + " AND d.owner_api_id IS NULL AND d.base_version_number IS NULL",
                    (row, index) -> new PublicationRead(true, row.getObject("api_id") == null ? null : version(row)), id);
            return results.isEmpty() ? new PublicationRead(false, null) : results.getFirst();
        });
    }

    // 管理状态投影与写事务内读取共用同一来源，故障不会伪装成缺失。
    Optional<AdminApiState> findApiState(UUID id) {
        return reads.execute(status -> findApiStateInTransaction(id));
    }

    // 下架与归档分别命名事务，管理锁内复核权限后才读取状态。
    LifecycleResult changeLifecycle(SessionPrincipal actor, Instant expiresAt, UUID id, LifecycleCommand command) {
        TransactionTemplate transaction = switch (command) {
            case UNPUBLISH -> unpublications;
            case ARCHIVE -> archives;
        };
        try {
            return transaction.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    return transition(id, command);
                } catch (DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new LifecycleRejected(LifecycleFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new LifecycleRejected(LifecycleFailure.ROLLED_BACK);
        } catch (TransactionException | DataAccessException | PersistenceException failure) {
            return new LifecycleRejected(LifecycleFailure.OUTCOME_UNKNOWN);
        }
    }

    // 已达目标时只读，合法转换只更新刚刚核对的状态和版本对应的主体。
    private LifecycleResult transition(UUID id, LifecycleCommand command) {
        var current = findApiStateInTransaction(id);
        if (current.isEmpty()) return new LifecycleRejected(LifecycleFailure.NOT_FOUND);
        AdminApiState state = current.get();
        if (state.status() == command.target) return new LifecycleCompleted(state);
        if (state.status() != command.source) return new LifecycleRejected(command.conflict);
        requireOneRow(jdbc.update("UPDATE platform_api SET status=? WHERE api_id=? AND status=? AND current_version_number=?",
                command.target.name(), id, command.source.name(), state.versionNumber()));
        return new LifecycleCompleted(new AdminApiState(id, state.invocationPath(), state.sourceDraftId(),
                state.sourceRevision(), state.versionNumber(), command.target));
    }

    // 单语句投影保证版本来源和当前状态来自同一主库快照。
    private Optional<AdminApiState> findApiStateInTransaction(UUID id) {
        return jdbc.query("SELECT v.api_id, v.source_draft_id, v.source_revision, v.version_number, a.status "
                        + "FROM platform_api a JOIN api_config_version v "
                        + "ON v.api_id=a.api_id AND v.version_number=a.current_version_number "
                        + "WHERE a.api_id=?",
                (row, index) -> new AdminApiState(row.getObject("api_id", UUID.class), "/api/invoke/" + id,
                        row.getObject("source_draft_id", UUID.class), row.getLong("source_revision"),
                        row.getInt("version_number"), ApiStatus.fromDatabase(row.getString("status"))), id)
                .stream().findFirst();
    }

    // 写入行数不符合不变量时回滚，不能返回未发生的成功。
    private static void requireOneRow(int changed) {
        if (changed != 1) throw new DataIntegrityViolationException("Unexpected API write row count");
    }

    // 冻结判断只依赖来源唯一版本的存在。
    private boolean hasPublication(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM api_config_version WHERE source_draft_id=?)", Boolean.class, id));
    }

    // 读取仅解码版本列，损坏快照不能伪装为尚未发布。
    private PublishedVersion version(ResultSet row) throws SQLException {
        return DraftSnapshots.version(row, "", mapper);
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
