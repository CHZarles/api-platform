package platform.identity;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

// 不提供发布开关属性，验证产品默认值，而非测试显式配置的 false。
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "identity.session.secure-cookie=false")
class ApiWorkingDraftDisabledApiTests extends WorkingDraftHttpTestSupport {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    // 默认关闭与启用上下文分别拥有容器，避免配置或数据库相互污染。
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        database(registry, postgres);
    }

    // W-Q2：首次发布及工作来源读写仍可用，默认关闭只拒绝产生后续版本。
    @Test
    void defaultOffPermitsDraftEditingButRejectsNewPublicationBeforeRevisionAndCompleteness() throws Exception {
        try (var admin = new Browser()) {
            admin.login("admin");
            var api = initialApi(admin, completeContent());
            String id = UUID.randomUUID().toString();
            String path = sourcePath(api.apiId(), id);
            json(admin.write(APIS + api.apiId() + "/working-drafts", "POST", createCommand(id, 1)), 201);
            var partial = mapper.createObjectNode().put("name", "尚未开放发布");
            assertSource(json(admin.write(path, "PUT", saveCommand(0, partial)), 200), api.apiId(), id, 1, 1, "EDITABLE", partial);
            var disabled = admin.write(path + "/publication", "POST", "{\"revision\":0}");
            problem(disabled, 409, "API_REPUBLICATION_DISABLED", "当前尚未开放新版本发布。");
            AuthDocumentation.documentDraft("working-draft-disabled", disabled, admin.session(), "{\"revision\":0}", mapper);
            assertSource(json(admin.get(path), 200), api.apiId(), id, 1, 1, "EDITABLE", partial);
            assertThat(json(admin.get(APIS + api.apiId()), 200).path("versionNumber").intValue()).isEqualTo(1);
            assertThat(json(admin.get(DRAFTS + "/" + api.sourceId() + "/publication"), 200)).isEqualTo(api.version());
            assertThat(json(admin.get(receiptPath(api.apiId(), api.sourceId())), 200)).isEqualTo(api.version());
            problem(admin.get(receiptPath(api.apiId(), id)), 404, "DRAFT_NOT_PUBLISHED");
            json(admin.write(APIS + api.apiId() + "/unpublish", "POST", ""), 200);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":0}"), 409, "API_NOT_PUBLISHED");
            var completed = completeContent().put("name", "下架期间补全");
            assertSource(json(admin.write(path, "PUT", saveCommand(1, completed)), 200), api.apiId(), id, 1, 2, "EDITABLE", completed);
            json(admin.write(APIS + api.apiId() + "/archive", "POST", ""), 200);
            problem(admin.write(path + "/publication", "POST", "{\"revision\":1}"), 409, "API_ARCHIVED", "API 已归档。");
            assertSource(json(admin.get(path), 200), api.apiId(), id, 1, 2, "READ_ONLY", completed);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM api_config_version", Long.class)).isEqualTo(1L);
        }
    }
}
