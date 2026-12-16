package platform.api.invocation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

import static platform.api.invocation.InvocationModels.*;

@Entity
@Table(name = "api_invocation_record")
class InvocationRecord {
    @Id private UUID id;
    @Column(name = "owner_id", nullable = false) private long ownerId;
    @Column(name = "api_id", nullable = false) private UUID apiId;
    @Column(name = "version_number", nullable = false) private int versionNumber;
    @Column(name = "started_at", nullable = false) private Instant startedAt;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private RecordState state;
    @Column(name = "http_status") private Integer httpStatus;
    @Enumerated(EnumType.STRING) @Column(name = "response_source", length = 8) private ResponseSource responseSource;
    @Column(name = "duration_ms") private Long durationMs;
    @Enumerated(EnumType.STRING) @Column(name = "error_code", length = 40) private RecordError errorCode;
    @Column(name = "upstream_attempted") private Boolean upstreamAttempted;

    // 仅供 JPA 装载。
    protected InvocationRecord() { }

    // 受理阶段只保存不可变的归属和版本，结果五列保持空值。
    InvocationRecord(RecordStart start, long ownerId, UUID apiId, int versionNumber) {
        id = start.id();
        startedAt = start.startedAt();
        this.ownerId = ownerId;
        this.apiId = apiId;
        this.versionNumber = versionNumber;
        state = RecordState.UNCONFIRMED;
    }
}
