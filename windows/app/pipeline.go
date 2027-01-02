// pipeline.go：v2.8.0 轻量配置管道。
//
// 把“订阅重写 + 自定义规则”改成有序步骤：全局覆写与单订阅覆写各一套，
// 可做 prepend-rules / append-rules / raw-yaml 三种操作，各带独立开关，
// 订阅刷新后保留（步骤存在 AppState.PipelineSteps 里，随状态存盘）。
// JS 步骤暂缓，不做。
//
// 应用顺序：全局步骤先、当前订阅步骤后；规则步骤按步骤顺序插到规则头部
// 或追加到末尾；raw-yaml 合并进整份配置（rules 追加、映射一层合并、
// 其余顶层键覆盖；受保护顶层键不许改）。
// 管道应用在 writeCoreConfig 里、yaml.Marshal 之前；校验不过直接报错，
// 调用方（applyConfigGuarded）走“校验 → 应用 → 健康检查 → 失败回滚”。
// 与安卓 ConfigPipeline 对齐（kind/level/受保护键一致）。
package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strings"

	"gopkg.in/yaml.v3"
)

// PipelineStep：一个管道步骤。
type PipelineStep struct {
	Kind    string `json:"kind"`    // prepend-rules / append-rules / raw-yaml
	Content string `json:"content"` // 规则行（多行 \n 分隔）或 YAML 文本
	Enabled bool   `json:"enabled"` // 独立开关
	Level   string `json:"level"`   // global，或 sub:<订阅名>
}

const (
	PipelineKindPrepend = "prepend-rules"
	PipelineKindAppend  = "append-rules"
	PipelineKindRawYAML = "raw-yaml"
	PipelineLevelGlobal = "global"
)

// PipelineSubLevel：单订阅级别标识。
func PipelineSubLevel(name string) string {
	return "sub:" + name
}

// pipelineProtectedKeys：raw-yaml 不许改的顶层键（与安卓一致）。
var pipelineProtectedKeys = map[string]bool{
	"proxies":             true,
	"proxy-groups":        true,
	"secret":              true,
	"external-controller": true,
	"mixed-port":          true,
	"socks-port":          true,
	"port":                true,
	"tun":                 true,
}

// ValidatePipelineStep：校验一步（JS 直接拒绝；空内容拒绝；
// 规则行至少三段（MATCH/FINAL 两段）、拒绝 ",,"；raw-yaml 必须能解析且顶层为映射）。
func ValidatePipelineStep(st PipelineStep) error {
	switch st.Kind {
	case PipelineKindPrepend, PipelineKindAppend, PipelineKindRawYAML:
	default:
		return fmt.Errorf("不支持的步骤类型 %q（只支持 prepend-rules / append-rules / raw-yaml）", st.Kind)
	}
	if strings.TrimSpace(st.Content) == "" {
		return fmt.Errorf("步骤内容不能为空")
	}
	switch st.Kind {
	case PipelineKindPrepend, PipelineKindAppend:
		for _, line := range splitPipelineRuleLines(st.Content) {
			if strings.Contains(line, ",,") {
				return fmt.Errorf("规则行格式不对：%q", line)
			}
			// 有效规则是“类型,匹配值,策略”三段；MATCH/FINAL 只有“类型,策略”两段。
			parts := strings.Split(line, ",")
			typ := strings.ToUpper(strings.TrimSpace(parts[0]))
			if typ == "MATCH" || typ == "FINAL" {
				if len(parts) != 2 {
					return fmt.Errorf("MATCH/FINAL 规则行应为“类型,策略”两段：%q", line)
				}
			} else if len(parts) < 3 {
				return fmt.Errorf("规则行至少要“类型,匹配值,策略”三段：%q", line)
			}
		}
	case PipelineKindRawYAML:
		var v interface{}
		if err := yaml.Unmarshal([]byte(st.Content), &v); err != nil {
			return fmt.Errorf("raw-yaml 解析失败：%v", err)
		}
		if _, ok := v.(map[string]interface{}); !ok {
			return fmt.Errorf("raw-yaml 顶层必须是映射")
		}
	}
	return nil
}

// splitPipelineRuleLines：规则文本按行拆（去空白、跳空行）。
func splitPipelineRuleLines(content string) []string {
	var out []string
	for _, line := range strings.Split(content, "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		out = append(out, line)
	}
	return out
}

// ApplyPipelineRuleSteps：规则步骤作用于 rules 列表——
// prepend 步骤按步骤顺序整体插到规则头部，append 追加到末尾，关掉的跳过。
func ApplyPipelineRuleSteps(rules []string, steps []PipelineStep) []string {
	var prepend, appends []string
	for _, st := range steps {
		if !st.Enabled {
			continue
		}
		lines := splitPipelineRuleLines(st.Content)
		switch st.Kind {
		case PipelineKindPrepend:
			prepend = append(prepend, lines...)
		case PipelineKindAppend:
			appends = append(appends, lines...)
		}
	}
	out := append([]string{}, prepend...)
	out = append(out, rules...)
	out = append(out, appends...)
	return out
}

// MergePipelineRawYAML：raw-yaml 合并进 cfg map——
// rules 追加；双方都是映射时一层深合并；其他顶层键覆盖；
// 受保护顶层键不动。
func MergePipelineRawYAML(cfg map[string]interface{}, rawYAML string) error {
	var v map[string]interface{}
	if err := yaml.Unmarshal([]byte(rawYAML), &v); err != nil {
		return err
	}
	for k, val := range v {
		if pipelineProtectedKeys[k] {
			continue
		}
		if k == "rules" {
			if arr, ok := val.([]interface{}); ok {
				var lines []string
				for _, e := range arr {
					if s, ok := e.(string); ok {
						lines = append(lines, s)
					}
				}
				if cur, ok := cfg["rules"].([]string); ok {
					cfg["rules"] = append(cur, lines...)
				} else if curI, ok := cfg["rules"].([]interface{}); ok {
					for _, l := range lines {
						curI = append(curI, l)
					}
					cfg["rules"] = curI
				} else {
					cfg["rules"] = lines
				}
			}
			continue
		}
		if existing, ok := cfg[k].(map[string]interface{}); ok {
			if incoming, ok := val.(map[string]interface{}); ok {
				for ik, iv := range incoming {
					existing[ik] = iv
				}
				continue
			}
		}
		cfg[k] = val
	}
	return nil
}

// pipelineStepsFor：取当前生效的步骤（只取开着的；全局先、当前订阅后）。
func pipelineStepsFor(steps []PipelineStep, subName string) []PipelineStep {
	var out []PipelineStep
	for _, st := range steps {
		if !st.Enabled {
			continue
		}
		if st.Level == PipelineLevelGlobal {
			out = append(out, st)
		}
	}
	if subName != "" {
		for _, st := range steps {
			if !st.Enabled {
				continue
			}
			if st.Level == PipelineSubLevel(subName) {
				out = append(out, st)
			}
		}
	}
	return out
}

// currentPipelineSubName：当前订阅的展示名（管道单订阅级别用；
// 聚合订阅或没订阅时返回 ""，单订阅步骤不生效）。
func (a *App) currentPipelineSubName() string {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.state.Aggregated {
		return ""
	}
	for _, s := range a.state.Subscriptions {
		if s.URL == a.state.SubscriptionURL {
			return subDisplayName(s.Name, s.URL)
		}
	}
	return ""
}

// applyPipelineToConfig：把管道应用到最终配置——
// 规则步骤作用于 rules，raw-yaml 合并进 cfg；
// 校验不过返回错误，调用方走守卫回滚。
func (a *App) applyPipelineToConfig(cfg map[string]interface{}, rules []string) ([]string, error) {
	a.mu.Lock()
	steps := append([]PipelineStep{}, a.state.PipelineSteps...)
	a.mu.Unlock()
	subName := a.currentPipelineSubName()
	ordered := pipelineStepsFor(steps, subName)
	for _, st := range ordered {
		if err := ValidatePipelineStep(st); err != nil {
			return nil, err
		}
	}
	rules = ApplyPipelineRuleSteps(rules, ordered)
	cfg["rules"] = rules
	for _, st := range ordered {
		if st.Kind == PipelineKindRawYAML {
			if err := MergePipelineRawYAML(cfg, st.Content); err != nil {
				return nil, err
			}
		}
	}
	// raw-yaml 可能把 cfg["rules"] 改成 []interface{}；统一回 []string。
	if arr, ok := cfg["rules"].([]interface{}); ok {
		var lines []string
		for _, e := range arr {
			if s, ok := e.(string); ok {
				lines = append(lines, s)
			}
		}
		cfg["rules"] = lines
		rules = lines
	}
	return rules, nil
}

// apiPipeline：配置管道读写接口（GET 列表；POST add/delete/toggle/set）。
// 改完走 rewriteAndRestart（配置守卫：校验 → 应用 → 健康检查 → 失败回滚）。
func apiPipeline(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		steps := append([]PipelineStep{}, app.state.PipelineSteps...)
		app.mu.Unlock()
		if steps == nil {
			steps = []PipelineStep{}
		}
		writeJSON(w, map[string]interface{}{
			"ok": true, "steps": steps,
			"current_sub": app.currentPipelineSubName(),
		})
		return
	}
	var req struct {
		Action string         `json:"action"` // add | delete | toggle | set
		Index  int            `json:"index"`
		Step   PipelineStep   `json:"step"`
		Steps  []PipelineStep `json:"steps"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	steps := append([]PipelineStep{}, app.state.PipelineSteps...)
	switch req.Action {
	case "add":
		if req.Step.Level == "" {
			req.Step.Level = PipelineLevelGlobal
		}
		req.Step.Enabled = true
		if err := ValidatePipelineStep(req.Step); err != nil {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		steps = append(steps, req.Step)
	case "delete":
		if req.Index < 0 || req.Index >= len(steps) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		steps = append(steps[:req.Index], steps[req.Index+1:]...)
	case "toggle":
		if req.Index < 0 || req.Index >= len(steps) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		steps[req.Index].Enabled = !steps[req.Index].Enabled
	case "set":
		for _, st := range req.Steps {
			if err := ValidatePipelineStep(st); err != nil {
				app.mu.Unlock()
				writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
				return
			}
		}
		steps = req.Steps
	default:
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	if steps == nil {
		steps = []PipelineStep{}
	}
	app.state.PipelineSteps = steps
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "steps": steps})
}
