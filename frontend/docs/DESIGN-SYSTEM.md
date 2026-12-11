# Design System

版本：Frontend Standards v1.0。设计决策已确认；既有实现按任务渐进完善，不代表已迁移或通过合规审计。

## 设计方向

现代、专业、克制的开发者控制台。通过语义颜色、边框、留白、层级建立视觉秩序，减少无功能价值的装饰。保留已有基础组件并渐进完善；默认图标库 Remix Icon。保留现有 Lucide 用法，触达时按价值迁移，不批量替换。

## 主题与语义令牌（必须）

正式支持 Claude、Supabase、Vercel、Zen、Mono、Discord 六套主题及 Light / Dark，共 12 种组合。现有 `src/style.css` 与 `src/styles/themes/` 是当前实现来源；规范不复制各主题色值。

- 业务组件必须使用语义化颜色，如 `bg-background`、`text-foreground`、`border-border`、`text-muted-foreground`、`bg-primary` / `text-primary-foreground`。
- 主题变量覆盖背景、前景、卡片、浮层、主次操作、边框、输入框、焦点、侧栏、图表、圆角及阴影等。品牌色与主题主色解耦；当前品牌浅色 #0E3183、深色 #7CA0EE。
- 禁止业务页面以固定灰阶、白底黑字等代替语义颜色，或局部重写全局主题。用户提供的颜色、必要的数据可视化颜色等真实数据语义属于例外，需保证可读性及主题兼容性。
- success / warning / info 等状态令牌按需统一补充。现有 Badge 的固定状态色在相关任务中渐进迁移；所有主题均需验证实际对比度。

## 字体、尺寸、间距

沿用现有 Inter、系统和中文无衬线字体栈；代码、API 路径及技术标识使用等宽字体。正文通常 14px，辅助信息 13px，元数据 12px，区块标题 18px，卡片标题 16px。常规页面标题由 [UI-UX](UI-UX.md) 唯一定义（常规控制台 20px）。字号层级为推荐基线，不能阻碍文本缩放及可访问性。

控制台默认控件高度 36px（已确认）；公开门户、认证、重要触控操作允许使用更舒适的 40–48px 规格。现有按钮尺寸 XS 24、SM 32、Default 36、LG 40px；根据语义和触控要求使用。保留主题控制的圆角，不以固定值破坏 Mono 等主题。

采用 4px 基础间距：图标与文字 4–8px，紧凑组件 8–12px，字段间 16px，容器内部 16–24px，主要区块 24–32px。页面边距以 UI-UX 为准；特殊布局可合理调整。

## 组件体系

| 层级 | 职责 |
| --- | --- |
| Primitive | HTML、Radix 等底层语义与行为 |
| UI | Button、Input、Badge、Dialog 等通用视觉与交互 |
| Composite | PageHeader、FormField、DataTable 等组合能力 |
| Business | API Key、草稿、账户等领域功能 |

优先复用现有组件和变体，再组合；仅当真实需求无法满足时扩展公共组件。保持业务语义与基础组件解耦。新增样式变体与 className 合并方式见 [DEVELOPMENT](DEVELOPMENT.md)。

### 主要组件语义

- Button：primary 表示主要操作，secondary / outline / ghost / light / link 依强调级别使用，destructive 表示危险操作。新代码优先 `primary` 而非同义的 `default`。异步提交提供加载与防重复机制；同一操作区优先一个主操作。
- Input：保留标签、焦点、错误、禁用、辅助说明等状态；不以 placeholder 代替标签。密码显示/隐藏须有可访问名称，敏感值处理依契约。
- Badge：default / neutral / success / warning / error / outline 表示明确含义；状态不能仅以颜色传达。业务状态文字依实际规则。
- 图标：默认 Remix Icon；12px 用于紧凑状态，16px 普通控件，16–20px 导航，20px 独立操作，特殊场景 24–48px。图标按钮有可访问名称；装饰图标不重复播报。

## 可访问性（必须以 WCAG 2.2 AA 为目标）

以 [WCAG 2.2](https://www.w3.org/TR/WCAG22/) 为标准来源。普通文字对比度至少 4.5:1、大号文字至少 3:1；适用的非文字视觉信息至少 3:1；指针目标原则上至少 24×24 CSS px，按标准例外处理。支持键盘操作、清晰焦点、标签/错误关联、浮层焦点管理、状态语义和减弱动态效果。适用内容在 320 CSS px 下重排，允许标准规定的双向布局例外。认证支持粘贴及密码管理器等辅助方式。

公共组件和主题变化需覆盖相应主题及可访问性验证，具体执行范围见 [TESTING](TESTING.md)。采用 Radix 或通过自动扫描不等同于符合完整 AA 标准。
