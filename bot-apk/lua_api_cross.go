package main

import (
	"encoding/json"
	"fmt"
	"sync"

	lua "github.com/yuin/gopher-lua"
)

// pluginSources 已加载 Lua 插件的源码注册表（id → 源码），供跨插件 api.require 重跑目标源码。
var (
	pluginSourcesMu sync.Mutex
	pluginSources   = map[string]string{}
)

// rememberPluginSource 记录插件源码到注册表（跨插件调用重跑用）。
func rememberPluginSource(id, src string) {
	if id == "" {
		return
	}
	pluginSourcesMu.Lock()
	defer pluginSourcesMu.Unlock()
	pluginSources[id] = src
}

// getPluginSource 取插件源码。
func getPluginSource(id string) (string, bool) {
	pluginSourcesMu.Lock()
	defer pluginSourcesMu.Unlock()
	s, ok := pluginSources[id]
	return s, ok
}

// registerCrossPluginAPI 注册跨插件调用与插件上下文 API：
//   - api.require(id) → 目标插件 plugin_api 表的懒生成 stub（跨 LState 用重跑调度器）
//   - plugin.id / plugin.dependencies（插件自身上下文，读 __PLUGIN_ID__ / plugin_dependencies）
func registerCrossPluginAPI(L *lua.LState, bm *BotManager) {
	api := L.NewTable()
	L.SetGlobal("api", api)
	L.SetField(api, "require", L.NewFunction(func(L *lua.LState) int {
		id := L.CheckString(1)
		if _, ok := getPluginSource(id); !ok {
			L.Push(lua.LNil)
			return 1
		}
		// 返回带 __index 的表：访问任意 key 时懒生成该 key 的调用 stub
		tbl := L.NewTable()
		mt := L.NewTable()
		mt.RawSetString("__index", L.NewFunction(func(L *lua.LState) int {
			key := lua.LVAsString(L.CheckAny(2))
			L.Push(newCrossPluginStub(L, bm, id, key))
			return 1
		}))
		L.SetMetatable(tbl, mt)
		L.Push(tbl)
		return 1
	}))

	plugin := L.NewTable()
	L.SetGlobal("plugin", plugin)
	L.SetField(plugin, "id", L.NewFunction(func(L *lua.LState) int {
		L.Push(L.GetGlobal("__PLUGIN_ID__"))
		return 1
	}))
	L.SetField(plugin, "dependencies", L.NewFunction(func(L *lua.LState) int {
		L.Push(L.GetGlobal("plugin_dependencies"))
		return 1
	}))
}

// newCrossPluginStub 返回一个 Lua 函数：序列化参数 → callPluginFunction → 结果回传调用方。
func newCrossPluginStub(L *lua.LState, bm *BotManager, pluginID, funcName string) *lua.LFunction {
	return L.NewFunction(func(L *lua.LState) int {
		n := L.GetTop()
		args := make([]any, 0, n)
		for i := 1; i <= n; i++ {
			args = append(args, luaToGo(L.Get(i)))
		}
		argsJSON, err := json.Marshal(args)
		if err != nil {
			L.RaiseError("api 跨插件调用参数序列化失败: %v", err)
		}
		res, err := callPluginFunction(bm, pluginID, funcName, string(argsJSON))
		if err != nil {
			L.RaiseError("api.require(%q).%s: %v", pluginID, funcName, err)
		}
		if res != "" {
			if v, e := jsonDecodeGo(res); e == nil {
				L.Push(goToLua(L, v))
				return 1
			}
		}
		L.Push(lua.LNil)
		return 1
	})
}

// callPluginFunction 在目标插件源码重跑的新 LState 里调用其全局 plugin_api[funcName]，
// 参数/结果均以 JSON 跨 state 传递。目标插件须已加载（源码在注册表）。
func callPluginFunction(bm *BotManager, pluginID, funcName, argsJSON string) (string, error) {
	src, ok := getPluginSource(pluginID)
	if !ok {
		return "", fmt.Errorf("插件 %q 未加载", pluginID)
	}
	var argVals []any
	if argsJSON != "" {
		v, err := jsonDecodeGo(argsJSON)
		if err != nil {
			return "", err
		}
		if arr, ok := v.([]any); ok {
			argVals = arr
		}
	}

	L := lua.NewState()
	defer L.Close()
	defer cancelLuaCtx(L)
	registerAllLuaAPI(L, bm)
	// 标记为"重跑执行上下文"，注册类 API 在重跑时跳过。
	L.SetGlobal("__RE_RUN__", lua.LTrue)
	// 不设 __PLUGIN_SRC__，重跑时 registerTrigger 走"跳过重复注册"分支，不污染触发器。
	L.SetGlobal("__PLUGIN_ID__", lua.LString(pluginID))
	if err := L.DoString(src); err != nil {
		return "", fmt.Errorf("重跑目标插件源码失败: %v", err)
	}
	apiTbl := L.GetGlobal("plugin_api")
	if apiTbl == lua.LNil {
		return "", fmt.Errorf("插件 %q 未导出 plugin_api", pluginID)
	}
	fn := L.GetField(apiTbl, funcName)
	if fn == lua.LNil {
		return "", fmt.Errorf("插件 %q 无导出函数 %q", pluginID, funcName)
	}
	argv := make([]lua.LValue, 0, len(argVals))
	for _, a := range argVals {
		argv = append(argv, goToLua(L, a))
	}
	if err := L.CallByParam(lua.P{Fn: fn, NRet: 1, Protect: true}, argv...); err != nil {
		return "", fmt.Errorf("调用插件 %q.%s 出错: %v", pluginID, funcName, err)
	}
	ret := L.Get(-1)
	L.Pop(1)
	if ret == lua.LNil {
		return "", nil
	}
	out, err := json.Marshal(luaToGo(ret))
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// callPluginFunctionAny 供 AI 工具调用插件**任意**函数（调试用）。
// 解析顺序：全局作用域优先（绝大多数插件函数是全局 function xxx() end），
// 再回退到 plugin_api 导出表。与 callPluginFunction 的差异在解析更宽松。
func callPluginFunctionAny(bm *BotManager, pluginID, funcName, argsJSON string) (string, error) {
	src, ok := getPluginSource(pluginID)
	if !ok {
		return "", fmt.Errorf("插件 %q 未加载", pluginID)
	}
	var argVals []any
	if argsJSON != "" {
		v, err := jsonDecodeGo(argsJSON)
		if err != nil {
			return "", err
		}
		if arr, ok := v.([]any); ok {
			argVals = arr
		}
	}

	L := lua.NewState()
	defer L.Close()
	defer cancelLuaCtx(L)
	registerAllLuaAPI(L, bm)
	L.SetGlobal("__RE_RUN__", lua.LTrue)
	L.SetGlobal("__PLUGIN_ID__", lua.LString(pluginID))
	if err := L.DoString(src); err != nil {
		return "", fmt.Errorf("重跑目标插件源码失败: %v", err)
	}
	fn := L.GetGlobal(funcName)
	if fn == lua.LNil {
		if apiTbl := L.GetGlobal("plugin_api"); apiTbl != lua.LNil {
			fn = L.GetField(apiTbl, funcName)
		}
	}
	if fn == lua.LNil {
		return "", fmt.Errorf("插件 %q 无函数 %q（既非全局函数也不在 plugin_api 导出）", pluginID, funcName)
	}
	argv := make([]lua.LValue, 0, len(argVals))
	for _, a := range argVals {
		argv = append(argv, goToLua(L, a))
	}
	if err := L.CallByParam(lua.P{Fn: fn, NRet: 1, Protect: true}, argv...); err != nil {
		return "", fmt.Errorf("调用插件 %q.%s 出错: %v", pluginID, funcName, err)
	}
	ret := L.Get(-1)
	L.Pop(1)
	if ret == lua.LNil {
		return "", nil
	}
	out, err := json.Marshal(luaToGo(ret))
	if err != nil {
		return "", err
	}
	return string(out), nil
}
