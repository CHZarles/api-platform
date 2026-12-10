package platform.api.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.UUID;

final class CatalogModels {
    // 目录对象只承载可供普通用户阅读的文档字段。
    private CatalogModels() { }

    record CatalogSummary(UUID apiId, String name) { }

    record CatalogPage(List<CatalogSummary> items, UUID nextAfter) {
        // 固定本次页面内容，保留显式空游标。
        CatalogPage {
            items = List.copyOf(items);
        }
    }

    record CatalogInputField(String location, String name, String type, boolean required) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record CatalogDetail(UUID apiId, int versionNumber, String name, String description, String method,
                         List<CatalogInputField> inputFields, String requestExample, String responseExample, String invocationPath) {
        // 固定已解码的字段顺序，避免调用方修改版本文档。
        CatalogDetail {
            inputFields = List.copyOf(inputFields);
        }
    }
}
