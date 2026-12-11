# 使用 Spring Data JPA 访问数据库

状态：已确认

## 决策

Java 后端使用 Spring Data JPA 访问 PostgreSQL，ORM 实现使用 Spring Boot 管理的 Hibernate 版本。实体映射用于常规读写；复杂查询可在需要时使用显式 JPQL 或 SQL。

Flyway 是数据库结构的唯一迁移机制。生产环境禁止由 Hibernate 自动创建、修改或删除数据库结构；应用配置使用校验模式，表结构变更通过版本化 Flyway SQL 脚本完成。

## 背景与理由

- 用户、角色、API、发布版本、Key 元数据和调用记录属于关系清晰的结构化数据，常规业务读写适合通过 ORM 表达。
- Spring Data JPA 与 Spring Boot 集成成熟，可减少常见 CRUD 操作的重复代码。
- Flyway 已选为模式迁移工具；明确分离 ORM 与迁移职责，避免运行时自动改表造成不可审查的结构变化。

## 后续决定

当前实体、SQL 投影与事务边界见[身份存储](../IDENTITY-DATABASE-DESIGN.md)、[API 存储](../API-DATABASE-DESIGN.md)和 [Key 存储](../API-KEY-DATABASE-DESIGN.md)。调用记录的索引、分页和查询方式在该功能设计时确定。
