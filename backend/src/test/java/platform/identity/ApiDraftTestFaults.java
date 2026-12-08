package platform.identity;

import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration(proxyBeanMethods = false)
class ApiDraftTestFaults {
    // 只使带标记请求的真实草稿 SQL 失败，其他会话及并发请求继续执行。
    @Bean
    HibernatePropertiesCustomizer draftSqlFaults() {
        return properties -> properties.put("hibernate.session_factory.statement_inspector", (StatementInspector) sql -> {
            if (sql.contains("api_draft") && (AccountStatusTestFaults.marker().equals("draft-detail-read") && sql.startsWith("select")
                    || AccountStatusTestFaults.marker().equals("draft-write") && sql.startsWith("insert"))) {
                throw new jakarta.persistence.PersistenceException("test draft SQL failure");
            }
            return sql;
        });
    }
}
