package main

import (
	"errors"
	"time"

	"github.com/OmineDev/flowers-for-machines/core/minecraft/protocol/packet"
)

// CommandChannel 命令通道。
type CommandChannel string

const (
	ChannelPlayer  CommandChannel = "player"  // 以玩家身份执行（权限低）
	ChannelConsole CommandChannel = "console" // 控制台来源（命令走 WS 自动化通道）
	ChannelAI      CommandChannel = "ai"      // AI/WS 自动化通道（权限最高）
)

// Valid 判断通道是否合法。
func (c CommandChannel) Valid() bool {
	switch c {
	case ChannelPlayer, ChannelConsole, ChannelAI:
		return true
	}
	return false
}

// normalizeCommandChannel 将通道别名统一为规范值，非法输入返回 error。
// 与 mcfunction.go 的 normalizeChannel 同语义，但返回带类型 + 校验错误。
func normalizeCommandChannel(raw string) (CommandChannel, error) {
	switch raw {
	case "0", "ai", "魔法指令", "magic", "AI", "Ai":
		return ChannelAI, nil
	case "1", "player", "玩家":
		return ChannelPlayer, nil
	case "2", "console", "控制台":
		return ChannelConsole, nil
	}
	return "", errors.New("未知命令通道: " + raw)
}

// SendCommandCh 统一命令分发：发指令 → 超时等待 → 返回结果。
// isTimeout 表示等待响应超时（命令可能已执行）。连接未就绪时回退到无响应发送。
// 命名带 Ch 后缀以避开 bot_conn.go 中既有的单参 SendCommand(cmd string)。
func (bm *BotManager) SendCommandCh(channel CommandChannel, cmd string, timeout time.Duration) (*packet.CommandOutput, bool, error) {
	if !channel.Valid() {
		return nil, false, errors.New("未知命令通道: " + string(channel))
	}
	switch channel {
	case ChannelPlayer:
		return bm.SendPlayerCommandWithTimeout(cmd, timeout)
	case ChannelConsole:
		// 控制台命令骑行 WS 自动化通道（与 SendConsole 对 /命令 的处理一致）。
		return bm.SendWSCommandWithTimeout(cmd, timeout)
	case ChannelAI:
		return bm.SendWSCommandWithTimeout(cmd, timeout)
	}
	return nil, false, errors.New("未知命令通道: " + string(channel))
}

// SendCommandNoWait 发指令但不等待响应。
func (bm *BotManager) SendCommandNoWait(channel CommandChannel, cmd string) error {
	switch channel {
	case ChannelPlayer, ChannelConsole:
		return bm.SendWOCmd(cmd)
	case ChannelAI:
		return bm.SendWSCommand(cmd)
	}
	return errors.New("未知命令通道: " + string(channel))
}
