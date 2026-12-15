package platform.api.draft;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import platform.api.UpstreamToken;
import platform.api.draft.DraftModels.CreateDraft;
import platform.api.draft.DraftModels.DraftContent;
import platform.api.draft.DraftModels.UpdateDraft;
import platform.api.draft.DraftSnapshots.StoredContent;
import platform.api.draft.WorkingDraftModels.SaveWorkingDraft;

import static org.assertj.core.api.Assertions.assertThat;

class BearerDraftRedactionTests {
    // 诊断输出不展开命令配置、替换值或存储字节，断言失败也不打印它们。
    @Test
    void hidesWriteCommandsAndStoredConfiguration() {
        String secret = UUID.randomUUID().toString();
        String name = UUID.randomUUID().toString();
        var replacement = Optional.of(UpstreamToken.parse(secret).orElseThrow());
        var content = new DraftContent(name, null, "GET", "https://example.test", "/stock", List.of(),
                "BEARER", null, null, null, null);
        byte[] bytes = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
        var stored = new StoredContent(name, null, "GET", "https://example.test", "/stock", "[]",
                "BEARER", bytes, null, null, null);
        var sensitive = List.of(secret, name, new String(bytes, StandardCharsets.US_ASCII),
                Base64.getEncoder().encodeToString(bytes), Arrays.toString(bytes));
        for (var value : List.of(new CreateDraft(UUID.randomUUID(), content, replacement),
                new UpdateDraft(0, content, replacement), new SaveWorkingDraft(0, content, replacement), stored)) {
            assertThat(sensitive.stream().noneMatch(value.toString()::contains))
                    .as("Redacted %s", value.getClass().getSimpleName()).isTrue();
        }
    }
}
