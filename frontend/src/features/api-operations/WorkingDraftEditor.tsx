import { Button, Card, Input, Label, SelectNative, Textarea } from '../../components/ui'
import type { WorkingConfiguration } from './workingDrafts'

type Props = {
  form: WorkingConfiguration
  editable: boolean
  busy: boolean
  onChange: (value: WorkingConfiguration) => void
}

function defaultInputField() {
  return { location: 'QUERY' as const, name: '', type: 'STRING' as const, required: false }
}

export function WorkingDraftEditor({ form, editable, busy, onChange }: Props) {
  function updateField<K extends keyof WorkingConfiguration>(key: K, value: WorkingConfiguration[K]) {
    onChange({ ...form, [key]: value })
  }
  function updateInput(index: number, patch: Record<string, unknown>) {
    const fields = (form.inputFields ?? []).map((field, position) => position === index ? { ...field, ...patch } : field)
    updateField('inputFields', fields)
  }
  function removeInput(index: number) {
    updateField('inputFields', (form.inputFields ?? []).filter((_, position) => position !== index))
  }
  function addInput() {
    updateField('inputFields', [...(form.inputFields ?? []), defaultInputField()])
  }

  return <div className="space-y-4">
      <Card className="space-y-4">
        <div className="space-y-1">
          <h3 className="text-sm font-semibold">基本信息</h3>
          <p className="text-xs text-muted-foreground">修改内容只会保存到工作草稿，不会发布新版本。</p>
        </div>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-name">API 名称</Label>
            <Input id="working-name" value={form.name} disabled={!editable || busy} onChange={event => updateField('name', event.target.value)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-description">说明</Label>
            <Input id="working-description" value={form.description ?? ''} disabled={!editable || busy} onChange={event => updateField('description', event.target.value || undefined)} />
          </div>
        </div>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-method">HTTP 方法</Label>
            <SelectNative id="working-method" value={form.method ?? ''} disabled={!editable || busy} onChange={event => updateField('method', event.target.value === 'GET' ? 'GET' : undefined)}>
              <option value="">未填写</option><option value="GET">GET</option>
            </SelectNative>
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-auth">上游认证</Label>
            <SelectNative id="working-auth" value={form.upstreamAuth ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamAuth', event.target.value === 'NONE' ? 'NONE' : undefined)}>
              <option value="">未填写</option><option value="NONE">NONE</option>
            </SelectNative>
          </div>
        </div>
      </Card>

      <Card className="space-y-4">
        <h3 className="text-sm font-semibold">上游配置</h3>
        <div className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="working-upstream">上游地址</Label>
            <Input id="working-upstream" value={form.upstreamBaseUrl ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamBaseUrl', event.target.value || undefined)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-path">上游路径</Label>
            <Input id="working-path" value={form.upstreamPath ?? ''} disabled={!editable || busy} onChange={event => updateField('upstreamPath', event.target.value || undefined)} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="working-timeout">超时（秒）</Label>
            <Input id="working-timeout" type="number" min={1} max={120} step={1} inputMode="numeric" value={form.timeoutSeconds === undefined ? '' : String(form.timeoutSeconds)} disabled={!editable || busy}
              onChange={event => updateField('timeoutSeconds', event.target.value === '' ? undefined : Number(event.target.value))} />
          </div>
        </div>
      </Card>

      <Card className="space-y-4">
        <div className="flex items-center justify-between gap-3">
          <div><h3 className="text-sm font-semibold">输入字段定义</h3><p className="text-xs text-muted-foreground">保留字段顺序、空数组和未定义三种状态。</p></div>
          {editable && <Button type="button" size="sm" variant="secondary" disabled={busy} onClick={addInput}>添加字段</Button>}
        </div>
        {form.inputFields === undefined ? <p className="rounded-lg border border-dashed border-border p-3 text-sm text-muted-foreground">未定义（保存时保持省略）</p>
          : form.inputFields.length === 0 ? <p className="rounded-lg border border-dashed border-border p-3 text-sm text-muted-foreground">空数组（0 项）</p>
            : <ol className="space-y-3">{form.inputFields.map((field, index) => <li key={index} className="space-y-3 rounded-lg border border-border p-3">
              <div className="flex items-center justify-between"><span className="text-xs font-medium text-muted-foreground">字段 {index + 1}</span>
                {editable && <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => removeInput(index)}>移除</Button>}</div>
              <div className="grid gap-3 sm:grid-cols-2">
                <div className="space-y-1"><Label htmlFor={'working-field-location-' + index}>位置</Label>
                  <SelectNative id={'working-field-location-' + index} value={field.location ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { location: event.target.value || undefined })}>
                    <option value="">未填写</option><option value="PATH">PATH</option><option value="QUERY">QUERY</option><option value="BODY">BODY</option>
                  </SelectNative></div>
                <div className="space-y-1"><Label htmlFor={'working-field-name-' + index}>字段名称</Label>
                  <Input id={'working-field-name-' + index} value={field.name ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { name: event.target.value || undefined })} /></div>
                <div className="space-y-1"><Label htmlFor={'working-field-type-' + index}>类型</Label>
                  <SelectNative id={'working-field-type-' + index} value={field.type ?? ''} disabled={!editable || busy} onChange={event => updateInput(index, { type: event.target.value || undefined })}>
                    <option value="">未填写</option>{['STRING', 'NUMBER', 'BOOLEAN', 'ARRAY', 'OBJECT'].map(type => <option key={type} value={type}>{type}</option>)}
                  </SelectNative></div>
                <div className="space-y-1"><Label htmlFor={'working-field-required-' + index}>必填</Label>
                  <SelectNative id={'working-field-required-' + index} value={field.required === undefined ? '' : String(field.required)} disabled={!editable || busy}
                    onChange={event => updateInput(index, { required: event.target.value === '' ? undefined : event.target.value === 'true' })}>
                    <option value="">未填写</option><option value="true">是</option><option value="false">否</option>
                  </SelectNative></div>
              </div>
            </li>)}</ol>}
        {editable && form.inputFields === undefined && <Button type="button" size="sm" variant="secondary" disabled={busy} onClick={addInput}>添加第一个字段</Button>}
      </Card>

      <Card className="space-y-4">
        <h3 className="text-sm font-semibold">调用示例</h3>
        <div className="space-y-1.5">
          <Label htmlFor="working-request-example">请求示例（原文保存）</Label>
          <Textarea id="working-request-example" rows={4} value={form.requestExample ?? ''} disabled={!editable || busy}
            onChange={event => updateField('requestExample', event.target.value || undefined)} />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="working-response-example">响应示例（原文保存）</Label>
          <Textarea id="working-response-example" rows={4} value={form.responseExample ?? ''} disabled={!editable || busy}
            onChange={event => updateField('responseExample', event.target.value || undefined)} />
        </div>
      </Card>

  </div>
}
