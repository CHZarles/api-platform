package platform.api.draft;

import java.util.Optional;
import java.util.UUID;
import platform.api.UpstreamToken;
import static platform.api.draft.DraftModels.*;

final class WorkingDraftModels {
    // 工作来源类型独立于初始草稿和 API 上下架状态。
    private WorkingDraftModels() { }

    enum SourceState { EDITABLE, READ_ONLY, FROZEN }
    record CreateWorkingDraft(UUID id, int baseVersionNumber) { }
    record SaveWorkingDraft(long revision, DraftContent configuration, Optional<UpstreamToken> replacement) {
        // 保存命令不输出请求内容。
        @Override public String toString() { return "SaveWorkingDraft[REDACTED]"; }
    }
    record WorkingDraftDetail(UUID id, UUID apiId, int baseVersionNumber, long revision,
                              SourceState state, DraftContent configuration) { }
}
