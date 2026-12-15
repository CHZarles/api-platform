package platform.api.draft;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import platform.identity.auth.web.ErrorResponses.FieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static platform.api.draft.DraftModels.*;

class DraftValidationTests {
    // 发布检查对内存中的非法旧配置也复用原名称、原点、路径和示例语法。
    @Test
    void rejectsInvalidSavedConfigurationBeforeConstructingSnapshot() {
        var errors = new ArrayList<FieldError>();
        var saved = new DraftContent(null, null, "TRACE", "http://host/path", "/{id}",
                List.of(), "TOKEN", null, 121, "{bad}", null);
        assertThat(DraftValidation.forPublication(saved, errors)).isNull();
        assertThat(errors).extracting(FieldError::field)
                .contains("name", "method", "upstreamBaseUrl", "upstreamPath", "upstreamAuth", "timeoutSeconds", "requestExample");
    }

    // 大数示例保持原文，默认只作用于不可变快照。
    @Test
    void snapshotCopiesFieldsAndKeepsExplicitFalse() {
        var rows = new ArrayList<InputField>();
        rows.add(new InputField("QUERY", " x ", "NUMBER", false));
        var saved = new DraftContent("名称", null, "GET", "http://169.254.169.254", "/stock", rows,
                "NONE", null, null, " { \"large\":1e9999 } ", null);
        var errors = new ArrayList<FieldError>();
        var snapshot = DraftValidation.forPublication(saved, errors);
        assertThat(errors).isEmpty();
        rows.clear();
        assertThat(snapshot.inputFields()).containsExactly(new PublishedInputField("QUERY", " x ", "NUMBER", false));
        assertThat(snapshot.timeoutSeconds()).isEqualTo(30);
        assertThat(snapshot.timeoutDefaulted()).isTrue();
        assertThat(snapshot.requestExample()).isEqualTo(" { \"large\":1e9999 } ");
        assertThat(saved.timeoutSeconds()).isNull();
    }
}
