package platform.api.draft;

import jakarta.persistence.PersistenceException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataRetrievalFailureException;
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
import platform.identity.auth.web.ErrorResponses.FieldError;
import platform.identity.user.ManagementAuthority;
import tools.jackson.databind.ObjectMapper;
import static platform.api.draft.DraftModels.*;
import static platform.api.draft.WorkingDraftModels.*;

@Service
class WorkingDraftService {
    enum CreateFailure { API_NOT_FOUND, ID_EXISTS, ID_CONFLICT, API_ARCHIVED, BASE_CONFLICT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface CreateResult permits Created, Existing, CreateRejected { }
    record Created(WorkingDraftDetail detail) implements CreateResult { }
    record Existing(WorkingDraftDetail detail) implements CreateResult { }
    record CreateRejected(CreateFailure failure) implements CreateResult { }
    enum SaveFailure { API_NOT_FOUND, NOT_FOUND, FROZEN, API_ARCHIVED, CONFLICT, REVISION_LIMIT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface SaveResult permits Saved, SaveRejected { }
    record Saved(WorkingDraftDetail detail) implements SaveResult { }
    record SaveRejected(SaveFailure failure) implements SaveResult { }
    enum PublishFailure { API_NOT_FOUND, NOT_FOUND, API_ARCHIVED, API_UNPUBLISHED, DISABLED, CONFLICT, BASE_CONFLICT,
        VERSION_LIMIT, ROLLED_BACK, OUTCOME_UNKNOWN }
    sealed interface PublishResult permits Published, InvalidContent, PublishRejected { }
    record Published(PublishedVersion version) implements PublishResult { }
    record InvalidContent(List<FieldError> errors) implements PublishResult { }
    record PublishRejected(PublishFailure failure) implements PublishResult { }
    enum ReadFailure { API_NOT_FOUND, WORKING_NOT_FOUND, SOURCE_NOT_FOUND, NOT_PUBLISHED }
    sealed interface DraftRead permits FoundDraft, DraftMissing { }
    record FoundDraft(WorkingDraftDetail detail) implements DraftRead { }
    record DraftMissing(ReadFailure failure) implements DraftRead { }
    sealed interface PublicationRead permits FoundPublication, PublicationMissing { }
    record FoundPublication(PublishedVersion version) implements PublicationRead { }
    record PublicationMissing(ReadFailure failure) implements PublicationRead { }

    private record ApiHead(UUID id, int version, ApiStatus status, UUID sourceId) { }
    private record SourceIdentity(UUID id, UUID owner, Integer base) { }
    private record SourceData(long revision, DraftSnapshots.StoredContent raw,
                              DraftSnapshots.StoredVersion publication, UUID slotOwner) { }
    private sealed interface StoredSource permits InitialSource, WorkingSource, ForeignSource { }
    private record InitialSource(SourceIdentity identity, SourceData data) implements StoredSource { }
    private record WorkingSource(SourceIdentity identity, SourceData data) implements StoredSource { }
    private record ForeignSource(SourceIdentity identity) implements StoredSource { }
    private record Snapshot(ApiHead api, UUID activeSourceId, StoredSource source) { }

    private static final String SNAPSHOT = """
            SELECT a.api_id AS requested_api_id, a.current_version_number, a.status AS api_status,
                   cv.source_draft_id AS current_source_id, w.draft_id AS active_source_id,
                   d.id AS draft_id, d.owner_api_id, d.base_version_number, d.revision,
                   d.name, d.description, d.method, d.upstream_base_url, d.upstream_path,
                   d.input_fields_json, d.upstream_auth, d.upstream_token_ciphertext, d.timeout_seconds, d.request_example, d.response_example,
                   sw.api_id AS source_slot_owner,
                   v.api_id AS p_api_id, v.version_number AS p_version_number,
                   v.source_draft_id AS p_source_draft_id, v.source_revision AS p_source_revision,
                   v.name AS p_name, v.description AS p_description, v.method AS p_method,
                   v.upstream_base_url AS p_upstream_base_url, v.upstream_path AS p_upstream_path,
                   v.input_fields_json AS p_input_fields_json, v.upstream_auth AS p_upstream_auth,
                   v.upstream_token_ciphertext AS p_upstream_token_ciphertext,
                   v.timeout_seconds AS p_timeout_seconds, v.timeout_defaulted AS p_timeout_defaulted,
                   v.request_example AS p_request_example, v.response_example AS p_response_example
            FROM (SELECT CAST(? AS uuid) AS api_id) requested
            LEFT JOIN platform_api a ON a.api_id=requested.api_id
            LEFT JOIN api_config_version cv ON cv.api_id=a.api_id AND cv.version_number=a.current_version_number
            LEFT JOIN api_working_draft w ON w.api_id=a.api_id
            LEFT JOIN api_draft d ON d.id=%s
            LEFT JOIN api_working_draft sw ON sw.draft_id=d.id
            LEFT JOIN api_config_version v ON v.source_draft_id=d.id
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ManagementAuthority authority;
    private final UpstreamTokenCodec tokens;
    private final boolean republishEnabled;
    private final TransactionTemplate creates;
    private final TransactionTemplate saves;
    private final TransactionTemplate publications;
    private final TransactionTemplate reads;

    // 管理命令沿用同一物理事务和管理锁，开关只影响尚未形成版本的发布。
    WorkingDraftService(JdbcTemplate jdbc, ObjectMapper mapper, ManagementAuthority authority,
                        PlatformTransactionManager manager, UpstreamTokenCodec tokens,
                        @Value("${api.publication.republish-enabled:false}") boolean republishEnabled) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.authority = authority;
        this.tokens = tokens;
        this.republishEnabled = republishEnabled;
        creates = writeTransaction(manager, "api-working-draft-create");
        saves = writeTransaction(manager, "api-working-draft-update");
        publications = writeTransaction(manager, "api-working-draft-publish");
        reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setName("api-working-draft-read");
    }

    // 同编号重放先于基准检查；不同编号只有当前基准才能汇合到共享槽。
    CreateResult create(SessionPrincipal actor, Instant expiresAt, UUID apiId, CreateWorkingDraft command) {
        try {
            return creates.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    Snapshot snapshot = load(apiId, command.id());
                    if (snapshot.api() == null) return new CreateRejected(CreateFailure.API_NOT_FOUND);
                    if (snapshot.source() instanceof WorkingSource source) {
                        if (source.identity().base() != command.baseVersionNumber())
                            return new CreateRejected(CreateFailure.ID_CONFLICT);
                        return new Existing(detail(snapshot, source));
                    }
                    if (snapshot.source() != null) return new CreateRejected(CreateFailure.ID_EXISTS);
                    if (snapshot.api().status() == ApiStatus.ARCHIVED) return new CreateRejected(CreateFailure.API_ARCHIVED);
                    if (snapshot.api().version() != command.baseVersionNumber())
                        return new CreateRejected(CreateFailure.BASE_CONFLICT);
                    if (snapshot.activeSourceId() != null) {
                        Snapshot active = loadActive(apiId);
                        if (!(active.source() instanceof WorkingSource source)) throw corrupt();
                        WorkingDraftDetail detail = detail(active, source);
                        if (detail.state() != SourceState.EDITABLE) throw corrupt();
                        return new Existing(detail);
                    }
                    Snapshot current = load(apiId, snapshot.api().sourceId());
                    SourceData original = frozenCurrent(current);
                    byte[] ciphertext = tokens.rebind(new VersionBinding(apiId, current.api().version()),
                            new DraftBinding(command.id()), original.publication().configuration().ciphertext());
                    requireOneRow(jdbc.update("""
                            INSERT INTO api_draft (id,name,description,method,upstream_base_url,upstream_path,
                                input_fields_json,upstream_auth,upstream_token_ciphertext,timeout_seconds,request_example,response_example,
                                revision,owner_api_id,base_version_number)
                            SELECT ?,name,description,method,upstream_base_url,upstream_path,input_fields_json,
                                upstream_auth,?,timeout_seconds,request_example,response_example,0,?,?
                            FROM api_draft WHERE id=? AND revision=?
                            """, command.id(), ciphertext, apiId, command.baseVersionNumber(), current.api().sourceId(), original.revision()));
                    requireOneRow(jdbc.update("INSERT INTO api_working_draft (api_id,draft_id) VALUES (?,?)", apiId, command.id()));
                    return new Created(new WorkingDraftDetail(command.id(), apiId, command.baseVersionNumber(), 0,
                            SourceState.EDITABLE, DraftSnapshots.content(original.raw(), mapper)));
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new CreateRejected(CreateFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new CreateRejected(CreateFailure.ROLLED_BACK);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return new CreateRejected(CreateFailure.OUTCOME_UNKNOWN);
        }
    }

    // 整份替换只变更原始内容和修订，冻结检查先于过期修订。
    SaveResult save(SessionPrincipal actor, Instant expiresAt, UUID apiId, UUID draftId, SaveWorkingDraft command) {
        try {
            return saves.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    Snapshot snapshot = load(apiId, draftId);
                    if (snapshot.api() == null) return new SaveRejected(SaveFailure.API_NOT_FOUND);
                    if (!(snapshot.source() instanceof WorkingSource source)) return new SaveRejected(SaveFailure.NOT_FOUND);
                    WorkingDraftDetail previous = detail(snapshot, source);
                    if (previous.state() == SourceState.FROZEN) return new SaveRejected(SaveFailure.FROZEN);
                    if (previous.state() == SourceState.READ_ONLY) return new SaveRejected(SaveFailure.API_ARCHIVED);
                    if (previous.revision() != command.revision()) return new SaveRejected(SaveFailure.CONFLICT);
                    if (previous.revision() == 9007199254740991L) return new SaveRejected(SaveFailure.REVISION_LIMIT);
                    DraftContent content = command.configuration();
                    byte[] ciphertext = DraftCredentials.save(tokens, draftId, content.upstreamAuth(), command.replacement(),
                            source.data().raw().ciphertext());
                    requireOneRow(jdbc.update("""
                            UPDATE api_draft SET name=?,description=?,method=?,upstream_base_url=?,upstream_path=?,
                                input_fields_json=?,upstream_auth=?,upstream_token_ciphertext=?,timeout_seconds=?,
                                request_example=?,response_example=?,revision=revision+1
                            WHERE id=? AND owner_api_id=? AND base_version_number=? AND revision=? AND revision<9007199254740991
                              AND NOT EXISTS (SELECT 1 FROM api_config_version WHERE source_draft_id=api_draft.id)
                              AND EXISTS (SELECT 1 FROM api_working_draft WHERE api_id=? AND draft_id=api_draft.id)
                            """, content.name(), content.description(), content.method(), content.upstreamBaseUrl(), content.upstreamPath(),
                            content.inputFields() == null ? null : mapper.writeValueAsString(content.inputFields()),
                            content.upstreamAuth(), ciphertext, content.timeoutSeconds(), content.requestExample(), content.responseExample(),
                            draftId, apiId, previous.baseVersionNumber(), command.revision(), apiId));
                    return new Saved(new WorkingDraftDetail(draftId, apiId, previous.baseVersionNumber(), previous.revision() + 1,
                            SourceState.EDITABLE, content.withTokenConfigured(DraftCredentials.configured(content.upstreamAuth(), ciphertext))));
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new SaveRejected(SaveFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new SaveRejected(SaveFailure.ROLLED_BACK);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return new SaveRejected(SaveFailure.OUTCOME_UNKNOWN);
        }
    }

    // 已提交版本先重放；新版本、当前引用和活动槽必须一起提交。
    PublishResult publish(SessionPrincipal actor, Instant expiresAt, UUID apiId, UUID draftId, PublishCommand command) {
        try {
            return publications.execute(status -> {
                try {
                    authority.lockAndCheck(actor, expiresAt);
                    Snapshot snapshot = load(apiId, draftId);
                    if (snapshot.api() == null) return new PublishRejected(PublishFailure.API_NOT_FOUND);
                    if (!(snapshot.source() instanceof WorkingSource source)) return new PublishRejected(PublishFailure.NOT_FOUND);
                    if (source.data().publication() != null) return new Published(frozen(snapshot, source.identity(), source.data()));
                    DraftContent saved = unpublishedSource(snapshot, source);
                    if (snapshot.api().status() == ApiStatus.ARCHIVED) return new PublishRejected(PublishFailure.API_ARCHIVED);
                    if (snapshot.api().status() == ApiStatus.UNPUBLISHED) return new PublishRejected(PublishFailure.API_UNPUBLISHED);
                    if (!republishEnabled) return new PublishRejected(PublishFailure.DISABLED);
                    if (source.data().revision() != command.revision()) return new PublishRejected(PublishFailure.CONFLICT);
                    if (source.identity().base() != snapshot.api().version()) return new PublishRejected(PublishFailure.BASE_CONFLICT);
                    var errors = new ArrayList<FieldError>();
                    PublishableContent content = DraftValidation.forPublication(saved, errors);
                    if (!errors.isEmpty()) return new InvalidContent(WorkingDraftValidation.configurationErrors(errors));
                    if (snapshot.api().version() == Integer.MAX_VALUE) return new PublishRejected(PublishFailure.VERSION_LIMIT);
                    int next = snapshot.api().version() + 1;
                    byte[] ciphertext = tokens.rebind(new DraftBinding(draftId), new VersionBinding(apiId, next),
                            source.data().raw().ciphertext());
                    requireOneRow(jdbc.update("""
                            INSERT INTO api_config_version (api_id,version_number,source_draft_id,source_revision,
                                name,description,method,upstream_base_url,upstream_path,input_fields_json,upstream_auth,
                                upstream_token_ciphertext,timeout_seconds,timeout_defaulted,request_example,response_example)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """, apiId, next, draftId, source.data().revision(), content.name(), content.description(), content.method(),
                            content.upstreamBaseUrl(), content.upstreamPath(), mapper.writeValueAsString(content.inputFields()),
                            content.upstreamAuth(), ciphertext, content.timeoutSeconds(), content.timeoutDefaulted(), content.requestExample(), content.responseExample()));
                    requireOneRow(jdbc.update("UPDATE platform_api SET current_version_number=? WHERE api_id=?"
                                    + " AND current_version_number=? AND status='PUBLISHED'", next, apiId, source.identity().base()));
                    requireOneRow(jdbc.update("DELETE FROM api_working_draft WHERE api_id=? AND draft_id=?", apiId, draftId));
                    jdbc.execute("SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE");
                    return new Published(new PublishedVersion(apiId, next, draftId, source.data().revision(), content));
                } catch (CredentialFailure | DataAccessException | PersistenceException | TransactionException failure) {
                    status.setRollbackOnly();
                    return new PublishRejected(PublishFailure.ROLLED_BACK);
                }
            });
        } catch (CannotCreateTransactionException | UnexpectedRollbackException failure) {
            return new PublishRejected(PublishFailure.ROLLED_BACK);
        } catch (DataAccessException | PersistenceException | TransactionException failure) {
            return new PublishRejected(PublishFailure.OUTCOME_UNKNOWN);
        }
    }

    // 活动读取使用单条联表语句，不取管理锁也不隐式建立来源。
    DraftRead active(UUID apiId) {
        return reads.execute(status -> {
            Snapshot snapshot = loadActive(apiId);
            if (snapshot.api() == null) return new DraftMissing(ReadFailure.API_NOT_FOUND);
            if (snapshot.activeSourceId() == null) return new DraftMissing(ReadFailure.WORKING_NOT_FOUND);
            if (!(snapshot.source() instanceof WorkingSource source)) throw corrupt();
            WorkingDraftDetail detail = detail(snapshot, source);
            if (detail.state() == SourceState.FROZEN) throw corrupt();
            return new FoundDraft(detail);
        });
    }

    // 稳定编号读取工作来源，永久归属不依赖活动槽。
    DraftRead find(UUID apiId, UUID draftId) {
        return reads.execute(status -> {
            Snapshot snapshot = load(apiId, draftId);
            if (snapshot.api() == null) return new DraftMissing(ReadFailure.API_NOT_FOUND);
            if (!(snapshot.source() instanceof WorkingSource source)) return new DraftMissing(ReadFailure.WORKING_NOT_FOUND);
            return new FoundDraft(detail(snapshot, source));
        });
    }

    // 统一历史入口按永久归属校验，不用错误版本关联过滤掉损坏事实。
    PublicationRead publication(UUID apiId, UUID sourceId) {
        return reads.execute(status -> {
            Snapshot snapshot = load(apiId, sourceId);
            if (snapshot.api() == null) return new PublicationMissing(ReadFailure.API_NOT_FOUND);
            if (snapshot.source() instanceof WorkingSource source) {
                if (source.data().publication() != null) return new FoundPublication(frozen(snapshot, source.identity(), source.data()));
                unpublishedSource(snapshot, source);
                return new PublicationMissing(ReadFailure.NOT_PUBLISHED);
            }
            if (snapshot.source() instanceof InitialSource source)
                return new FoundPublication(frozen(snapshot, source.identity(), source.data()));
            return new PublicationMissing(ReadFailure.SOURCE_NOT_FOUND);
        });
    }

    // 所有写模板采用相同的隔离级别和超时，结果仍以实际事务完成为准。
    private static TransactionTemplate writeTransaction(PlatformTransactionManager manager, String name) {
        var transaction = new TransactionTemplate(manager);
        transaction.setName(name);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        return transaction;
    }

    // 指定来源、活动槽、当前版本和发布事实取自同一 SQL 快照。
    private Snapshot load(UUID apiId, UUID sourceId) {
        return jdbc.queryForObject(SNAPSHOT.formatted("CAST(? AS uuid)"), (row, index) -> snapshot(row), apiId, sourceId);
    }

    // 当前槽为空和槽引用损坏在同一语句中可以明确区分。
    private Snapshot loadActive(UUID apiId) {
        return jdbc.queryForObject(SNAPSHOT.formatted("w.draft_id"), (row, index) -> snapshot(row), apiId);
    }

    // 先判定归属再解码私有内容，错误 API 下的来源始终表现为不存在。
    private Snapshot snapshot(ResultSet row) throws SQLException {
        UUID apiId = row.getObject("requested_api_id", UUID.class);
        if (apiId == null) return new Snapshot(null, null, null);
        UUID currentSource = row.getObject("current_source_id", UUID.class);
        int currentVersion = row.getInt("current_version_number");
        ApiStatus apiStatus = ApiStatus.fromDatabase(row.getString("api_status"));
        if (currentVersion < 1 || currentSource == null) throw corrupt();
        var api = new ApiHead(apiId, currentVersion, apiStatus, currentSource);
        UUID activeId = row.getObject("active_source_id", UUID.class);
        UUID draftId = row.getObject("draft_id", UUID.class);
        if (draftId == null) return new Snapshot(api, activeId, null);
        UUID owner = row.getObject("owner_api_id", UUID.class);
        Integer base = row.getObject("base_version_number", Integer.class);
        var identity = new SourceIdentity(draftId, owner, base);
        UUID publicationApi = row.getObject("p_api_id", UUID.class);
        if (owner != null && !owner.equals(apiId) || owner == null
                && (!apiId.equals(publicationApi) || row.getInt("p_version_number") != 1))
            return new Snapshot(api, activeId, new ForeignSource(identity));
        if ((owner == null) != (base == null) || base != null && base < 1) throw corrupt();
        var version = publicationApi == null ? null : DraftSnapshots.storedVersion(row, "p_");
        var data = new SourceData(row.getLong("revision"), DraftSnapshots.storedContent(row, ""), version,
                row.getObject("source_slot_owner", UUID.class));
        StoredSource source = owner == null ? new InitialSource(identity, data) : new WorkingSource(identity, data);
        return new Snapshot(api, activeId, source);
    }

    // 已发布来源永久冻结，未发布来源的写权限取自同一快照的主体状态。
    private WorkingDraftDetail detail(Snapshot snapshot, WorkingSource source) {
        SourceState state;
        if (source.data().publication() == null) {
            unpublishedSource(snapshot, source);
            if (source.identity().base() != snapshot.api().version()) throw corrupt();
            state = snapshot.api().status() == ApiStatus.ARCHIVED ? SourceState.READ_ONLY : SourceState.EDITABLE;
        } else {
            frozen(snapshot, source.identity(), source.data());
            state = SourceState.FROZEN;
        }
        return new WorkingDraftDetail(source.identity().id(), source.identity().owner(), source.identity().base(),
                source.data().revision(), state, DraftSnapshots.content(source.data().raw(), mapper));
    }

    // 未发布来源必须占用本 API 的唯一槽，基准冲突按发布命令的优先级处理。
    private DraftContent unpublishedSource(Snapshot snapshot, WorkingSource source) {
        if (source.data().publication() != null || !source.identity().id().equals(snapshot.activeSourceId())
                || !snapshot.api().id().equals(source.data().slotOwner())) throw corrupt();
        return validateRaw(source.data());
    }

    // 冻结关系同时核对身份、修订、版本相邻性和原始配置对应的有效快照。
    private PublishedVersion frozen(Snapshot snapshot, SourceIdentity identity, SourceData data) {
        var stored = data.publication();
        long expected = identity.base() == null ? 1L : (long) identity.base() + 1;
        if (stored == null || !snapshot.api().id().equals(stored.apiId()) || !identity.id().equals(stored.sourceDraftId())
                || stored.sourceRevision() != data.revision() || stored.versionNumber() != expected
                || stored.versionNumber() > snapshot.api().version() || data.slotOwner() != null) throw corrupt();
        DraftContent saved = validateRaw(data);
        var errors = new ArrayList<FieldError>();
        PublishableContent content = DraftValidation.forPublication(saved, errors);
        PublishedVersion version = DraftSnapshots.version(stored, mapper);
        if (!errors.isEmpty() || !version.configuration().equals(content)) throw corrupt();
        return version;
    }

    // 建立时只复制当前版本的永久冻结来源，并核对当前指针与来源回执一致。
    private SourceData frozenCurrent(Snapshot snapshot) {
        SourceIdentity identity;
        SourceData data;
        if (snapshot.source() instanceof InitialSource source) {
            identity = source.identity();
            data = source.data();
        } else if (snapshot.source() instanceof WorkingSource source) {
            identity = source.identity();
            data = source.data();
        } else throw corrupt();
        PublishedVersion version = frozen(snapshot, identity, data);
        if (version.versionNumber() != snapshot.api().version() || !identity.id().equals(snapshot.api().sourceId())) throw corrupt();
        return data;
    }

    // 存储损坏不能以成功详情或发布完整性提示掩盖。
    private DraftContent validateRaw(SourceData data) {
        if (data.revision() < 0 || data.revision() > 9007199254740991L) throw corrupt();
        return DraftSnapshots.content(data.raw(), mapper);
    }

    // 管理锁内任何非一行写入都回滚，不能返回未发生的成功。
    private static void requireOneRow(int changed) {
        if (changed != 1) throw new DataIntegrityViolationException("Unexpected working draft write row count");
    }

    // 故障消息固定且不包含来源配置或数据库细节。
    private static DataRetrievalFailureException corrupt() {
        return new DataRetrievalFailureException("Inconsistent working draft source");
    }
}
