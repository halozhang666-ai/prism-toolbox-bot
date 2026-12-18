package main

import (
	"embed"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"sync"
)

// aiSkillsFS 内嵌技能知识文件（打包进二进制，本地加载，无需网络）。
//
//go:embed skills
var aiSkillsFS embed.FS

// AISkill 一个可加载到 AI 上下文的技能（知识包），内容随 App 打包。
type AISkill struct {
	ID          string   `json:"id"`
	Name        string   `json:"name"`
	Description string   `json:"description"`
	Sources     []string `json:"-"` // 内嵌文件相对路径（不暴露给前端）
}

// aiSkills 内置技能列表。内容来自 MiemieMethod/bedrock-docs（基岩版中文文档），打包在 skills/ 下。
var aiSkills = []*AISkill{
	{
		ID:          "bedrock-commands",
		Name:        "基岩版指令",
		Description: "Minecraft 基岩版命令/选择器/坐标/参数权威参考（已内置）",
		Sources: []string{
			"skills/bedrock-commands/index.md",
			"skills/bedrock-commands/command-list.md",
			"skills/bedrock-commands/selector-parameter.md",
			"skills/bedrock-commands/command-argument-type.md",
		},
	},
	{
		ID:          "fmbe-display",
		Name:        "FMbe 显示实体",
		Description: "FMbe（狐狸方块实体）：用骨骼动画 playanimation 制作展示物品/方块动画（已内置）",
		Sources: []string{
			"skills/fmbe-display/display-entities.md",
		},
	},
}

// aiSkillStore 技能加载状态 + 内容缓存。
type aiSkillStore struct {
	mu      sync.Mutex
	path    string
	loaded  map[string]bool   // 已加载（落盘持久化）
	content map[string]string // 已拉取内容（内存缓存）
}

// aiSkillStore global 技能存储。路径由 StartServer 里 setPath 初始化。
var skillStore = &aiSkillStore{}

// skillByID 返回内置技能定义。
func skillByID(id string) *AISkill {
	for _, s := range aiSkills {
		if s.ID == id {
			return s
		}
	}
	return nil
}

// resolveSkill 按 id 或名称解析技能（供 AI 的 load_skill 工具用）。
func resolveSkill(idOrName string) *AISkill {
	for _, s := range aiSkills {
		if s.ID == idOrName || s.Name == idOrName {
			return s
		}
	}
	return nil
}

// setPath 设置持久化路径并加载已加载技能 id。
func (s *aiSkillStore) setPath(dataDir string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.path = dataDir + "/ai_skills.json"
	s.loaded = map[string]bool{}
	s.content = map[string]string{}
	if data, err := os.ReadFile(s.path); err == nil {
		var ids []string
		if json.Unmarshal(data, &ids) == nil {
			for _, id := range ids {
				if skillByID(id) != nil {
					s.loaded[id] = true
				}
			}
		}
	}
}

// saveLoaded 持久化已加载技能 id（调用方需持锁）。
func (s *aiSkillStore) saveLoaded() {
	if s.path == "" {
		return
	}
	var ids []string
	for id := range s.loaded {
		ids = append(ids, id)
	}
	data, _ := json.MarshalIndent(ids, "", "  ")
	_ = os.WriteFile(s.path, data, 0644)
}

// List 返回所有内置技能及加载状态。
func (s *aiSkillStore) List() []map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]map[string]any, 0, len(aiSkills))
	for _, sk := range aiSkills {
		out = append(out, map[string]any{
			"id":          sk.ID,
			"name":        sk.Name,
			"description": sk.Description,
			"loaded":      s.loaded[sk.ID],
		})
	}
	return out
}

// Load 从内嵌文件拼装一个技能的知识内容并标记为已加载（本地，无需网络）。
func (s *aiSkillStore) Load(id string) (string, error) {
	sk := skillByID(id)
	if sk == nil {
		return "", fmt.Errorf("未知技能: %s", id)
	}
	var sb strings.Builder
	sb.WriteString("# 技能：" + sk.Name + "\n")
	for _, src := range sk.Sources {
		text, err := aiSkillsFS.ReadFile(src)
		if err != nil {
			return "", fmt.Errorf("读取技能文件 %s 失败: %v", src, err)
		}
		sb.WriteString("\n--- 来源: " + src + " ---\n")
		sb.WriteString(string(text))
	}
	s.mu.Lock()
	s.loaded[id] = true
	s.content[id] = sb.String()
	s.saveLoaded()
	s.mu.Unlock()
	return sb.String(), nil
}

// Unload 卸载一个技能。
func (s *aiSkillStore) Unload(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.loaded, id)
	delete(s.content, id)
	s.saveLoaded()
}

// BuildContext 把所有已加载技能的内容拼成知识块；缓存缺失时尝试现场拉取（失败则跳过）。
func (s *aiSkillStore) BuildContext() string {
	s.mu.Lock()
	loaded := make([]string, 0, len(s.loaded))
	for id := range s.loaded {
		loaded = append(loaded, id)
	}
	s.mu.Unlock()
	var sb strings.Builder
	for _, id := range loaded {
		s.mu.Lock()
		content := s.content[id]
		s.mu.Unlock()
		if content == "" {
			// 缓存缺失（如重启后）→ 现场拉取，失败跳过
			if c, err := s.Load(id); err == nil {
				content = c
			}
		}
		if content != "" {
			sb.WriteString("\n\n===== 技能知识库: " + id + " =====\n" + content)
		}
	}
	return sb.String()
}
