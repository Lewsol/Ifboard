-- 仓库根目录运行 lua ifboard/tests/candidate_order.lua。用临时内存文件驱动两端处理器和实际过滤器。
package.path = "ifboard/data/lua/?.lua;" .. package.path
local learn = require("ifb_learn")
local android = require("ifb_forget")
local win = require("ifb_learn_processor")
local files = {}
rime_api = { get_user_data_dir = function() return "." end }
io.open = function(name, mode)
  if mode ~= "ab" and not files[name] then return end
  return {
    read = function() return files[name] end,
    write = function(_, ...) files[name] = (files[name] or "") .. table.concat({...}); return true end,
    close = function() return true end
  }
end
function Candidate(kind, s, e, text, comment)
  return { type = kind, start = s, _end = e, text = text, comment = comment or "" }
end
function ShadowCandidate(c, kind, text, comment)
  return Candidate(kind, c.start, c._end, text, comment)
end

local words = { "无锡", "微信", "危险", "微笑", "外星", "无线", "我" }
local schema = { schema_id = "rime_ice", page_size = 5 }
local menu, props = {}, {}
local seg = { start = 0, _end = 2, selected_index = 0, menu = true }
function seg:get_candidate_at(i) return menu[i+1] end
local ctx = { input = "wx", composition = { back = function() return seg end } }
function ctx:get_property(k) return props[k] or "" end
function ctx:set_property(k, v) props[k] = v end
function ctx:is_composing() return self.input ~= "" end
function ctx:get_option() return false end
function ctx:has_menu() return #menu > 0 end
local env = { engine = { context = ctx, schema = schema }, buf = "" }

function ctx:refresh_non_confirmed_composition()
  menu = {}
  local i = 0
  local function next_word()
    i = i + 1
    local text = words[i]
    if text then return Candidate("phrase", seg.start, text == "我" and 1 or seg._end, text) end
  end
  function yield(c) menu[#menu+1] = c end
  learn.func({iter = function() return next_word end}, env)
end
local function check(expected)
  local out = {}
  for _, c in ipairs(menu) do out[#out+1] = c.text end
  local got = table.concat(out, " ")
  assert(got == expected, got .. " != " .. expected)
end
local function press(processor, code, ctrl)
  local function no() return false end
  local function mod() return ctrl end
  return processor.func({keycode=code, release=no, ctrl=mod, shift=mod, super=no, alt=no}, env)
end
local function shortcut(code, index)
  seg.selected_index = index
  assert(press(win, code, true) == 1)
end
local function mobile(op, index)
  assert(press(android, 0x0F100000 + op * 65536 + index) == 1)
end
ctx:refresh_non_confirmed_composition()
local original = table.concat(words, " ")
check(original)
shortcut(0xff50, 1)
check("微信 无锡 危险 微笑 外星 无线 我")
assert(menu[1].comment == "↑")
schema.schema_id = "double_pinyin_flypy"
ctx:refresh_non_confirmed_composition()
check(original)
schema.schema_id = "rime_ice"
ctx.input, seg._end = "wxx", 3
ctx:refresh_non_confirmed_composition()
check(original)
ctx.input, seg._end, seg.start = "wx", 2, 1
ctx:refresh_non_confirmed_composition()
check(original)
seg.start = 0
ctx:refresh_non_confirmed_composition()
mobile(1, 3)
check("微笑 微信 无锡 危险 外星 无线 我")
shortcut(0xff54, 0)
check("微信 微笑 无锡 危险 外星 无线 我")
assert(seg.selected_index == 1)
assert(press(win, 0xff52, true) == 1)
assert(seg.selected_index == 0)
check("微笑 微信 无锡 危险 外星 无线 我")
shortcut(0xff57, 0)
mobile(2, 1)
check(original)
seg.selected_index = 5
mobile(9, 0) -- 悬浮窗第二页第一项
check("无线 无锡 微信 危险 微笑 外星 我")
mobile(2, 0)
mobile(1, 6)
assert(menu[1].text == "我" and menu[1]._end == 1)
mobile(2, 0)
shortcut(0xff53, 1)
check("微 信")
assert(press(win, 0xff1b, false) == 1)
check(original)
shortcut(0xff0d, 1)
assert(files["./ifb_completions.txt"] == "wx\t微信\n")
shortcut(0xffff, 1)
check("无锡 危险 微笑 外星 无线 我")
mobile(0, 256)
local extra = "纠错词"
for i=1,#extra do mobile(0, extra:byte(i)) end
mobile(1, 0)
assert(menu[1].text == extra)
learn.blocked[extra] = true
ctx:refresh_non_confirmed_composition()
check("无锡 危险 微笑 外星 无线 我")
assert(press(win, 0xff50, false) == 2)
ctx.input = ""
assert(press(win, 0xff50, true) == 2)
