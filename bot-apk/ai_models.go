package main

import (
	"encoding/json"
	"fmt"
	"os"
	"sync"

	"bot-apk/config"
)

// AIModel 一个配置好的 LLM 模型。
type AIModel struct {
	Name      string `json:"name"`      // 本地自定义名（唯一，用户自己起）
	Provider  string `json:"provider"`  // "anthropic" | "openai"（openai 兼容 DeepSeek/Qwen/GLM/Ollama 等）
	BaseURL   string `json:"base_url"`  // 请求地址，如 https://api.openai.com / https://api.deepseek.com / http://localhost:11434
	APIKey    string `json:"api_key"`   // 密钥（明文存储，与 token 一致）
	ModelID   string `json:"model_id"`  // 供应商侧模型 id，如 gpt-4o / deepseek-chat / claude-sonnet-5
	Thinking  string `json:"thinking"`  // 思考强度：off | low | medium | high
	Streaming bool   `json:"streaming"` // 是否流式输出
	Builtin   bool   `json:"builtin"`   // 内置模型（不可删除/编辑，由代码运行时提供）
}

// BuiltinModelName 内置模型名：指向 prism 的 AI 代理（https://prism.adblanlu.qzz.io/api/prism/ai），
// 由 prism 自动选择/降级模型。连接密钥用用户登录 prism 后持有的 token（lastPrismToken）。
const BuiltinModelName = "prism自动"

// 供应商常量。
const (
	ProviderAnthropic = "anthropic"
	ProviderOpenAI    = "openai"
)

// 思考强度 → anthropic 预算 / openai reasoning_effort 的映射。
const (
	ThinkingOff = "off"
)

var (
	thinkingBudget = map[string]int{"low": 2048, "medium": 8192, "high": 16384}
	thinkingEffort = map[string]string{"low": "low", "medium": "medium", "high": "high"}
)

// aiModelStore 模型注册表：内存 + 落盘 <dataDir>/ai_models.json。
type aiModelStore struct {
	mu     sync.Mutex
	path   string
	models []*AIModel
}

// aiStore 全局模型注册表。路径由 StartServer 里 aiModelStore.setPath(dataDir) 初始化。
var aiStore = &aiModelStore{}

// setPath 设置持久化路径并加载已有模型（StartServer 时调用一次）。
func (s *aiModelStore) setPath(dataDir string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.path = dataDir + "/ai_models.json"
	if data, err := os.ReadFile(s.path); err == nil {
		_ = json.Unmarshal(data, &s.models)
	}
	if s.models == nil {
		s.models = []*AIModel{}
	}
}

// saveLocked 把模型列表写回磁盘（调用方需持锁）。
func (s *aiModelStore) saveLocked() {
	if s.path == "" {
		return
	}
	data, _ := json.MarshalIndent(s.models, "", "  ")
	_ = os.WriteFile(s.path, data, 0644)
}

// builtin 返回内置模型「prism自动」。APIKey 动态取当前 prism token（由用户登录 prism 配置）；
// 优先用持久化的 config.Token，其次用登录/连接时记录的 lastPrismToken；两者皆空（未登录）时
// 请求 prism 代理会返回 401。
func (s *aiModelStore) builtin() *AIModel {
	token := lastPrismToken
	if c := config.ReloadConfig(); c != nil && c.Token != "" {
		token = c.Token
	}
	return &AIModel{
		Name:      BuiltinModelName,
		Provider:  ProviderOpenAI,
		BaseURL:   "https://prism.adblanlu.qzz.io/api/prism/ai",
		ModelID:   "auto",
		Thinking:  ThinkingOff,
		Streaming: true,
		APIKey:    token,
		Builtin:   true,
	}
}

// List 返回模型列表（拷贝，防外部改共享内存）。内置模型在前，随后是用户模型。
func (s *aiModelStore) List() []*AIModel {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []*AIModel{s.builtin()}
	for _, m := range s.models {
		cp := *m
		out = append(out, &cp)
	}
	return out
}

// Get 按自定义名取模型。内置模型名直接返回内置模型。
func (s *aiModelStore) Get(name string) *AIModel {
	if name == BuiltinModelName {
		return s.builtin()
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, m := range s.models {
		if m.Name == name {
			return m
		}
	}
	return nil
}

// Add 新增或更新模型（同名覆盖）。
func (s *aiModelStore) Add(m *AIModel) error {
	if m.Name == "" {
		return fmt.Errorf("模型名不能为空")
	}
	if m.Name == BuiltinModelName {
		return fmt.Errorf("内置模型「%s」不可编辑", BuiltinModelName)
	}
	if m.Provider != ProviderAnthropic && m.Provider != ProviderOpenAI {
		return fmt.Errorf("不支持的供应商: %s（仅 anthropic / openai）", m.Provider)
	}
	if m.BaseURL == "" {
		return fmt.Errorf("请求地址不能为空")
	}
	if m.ModelID == "" {
		return fmt.Errorf("模型ID不能为空")
	}
	if m.Thinking == "" {
		m.Thinking = ThinkingOff
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, x := range s.models {
		if x.Name == m.Name {
			*x = *m
			s.saveLocked()
			return nil
		}
	}
	s.models = append(s.models, m)
	s.saveLocked()
	return nil
}

// Delete 按自定义名删除模型。内置模型不可删除。
func (s *aiModelStore) Delete(name string) {
	if name == BuiltinModelName {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, m := range s.models {
		if m.Name == name {
			s.models = append(s.models[:i], s.models[i+1:]...)
			break
		}
	}
	s.saveLocked()
}
