-- 在仓库根目录运行 lua ifboard/tests/personal_words.lua。用内存文件和数据表模拟两端共用的状态。
package.path = "ifboard/data/lua/?.lua;" .. package.path
local learn = require("ifb_learn")
local android = require("ifb_forget")
local win = require("ifb_learn_processor")
local files, data, db = {}, {}, {}
rime_api = { get_user_data_dir = function() return "." end, get_shared_data_dir = function() return "." end }
io.open = function(path, mode)
  if not files[path] and mode ~= "ab" then return end
  return {
    read = function() return files[path] end,
    write = function(_, ...) files[path] = (files[path] or "") .. table.concat({...}); return true end,
    close = function() return true end,
  }
end
function LevelDb() return db end
function db:loaded() return true end
function db:fetch(k) return data[k] end
function db:update(k, v) data[k] = v end
function db:query(prefix)
  return { iter = function()
    return coroutine.wrap(function()
      for k, v in pairs(data) do
        if k:sub(1, #prefix) == prefix then coroutine.yield(k, v) end
      end
    end)
  end }
end
function Candidate(kind, s, e, text)
  return { type=kind, start=s, _end=e, text=text, get_genuine=function(self) return self end }
end
local selected, deletes, refreshes = nil, {}, 0
local seg = { start=0, get_selected_candidate=function() return selected end }
local ctx = {
  input="", ascii=true, composition={ back=function() return seg end },
  is_composing=function(self) return self.input ~= "" end,
  has_menu=function() return selected ~= nil end,
  get_property=function() return "" end,
  get_option=function(self, k) return k == "ascii_mode" and self.ascii end,
  refresh_non_confirmed_composition=function() refreshes = refreshes + 1 end,
  commit_notifier={ connect=function() end },
  delete_notifier={ connect=function(_, cb) deletes[#deletes+1]=cb end },
}
local config = { get_bool=function() return false end }
local env = { engine={context=ctx, schema={schema_id="rime_ice", config=config}}, buf="" }
env.layout = { size=6, syl={wo=true, yong=true} }
require("ifb_pinyin").query = function(_, code)
  if code == "woyong" then return Candidate("phrase", 0, #code, "我用") end
end
android.init(env)
learn.init(env)

local function no() return false end
local function press(processor, code)
  processor.func({keycode=code, release=no, ctrl=no, alt=no, super=no, shift=no}, env)
end
local function command(arg) press(android, 0x0F170000 + arg) end
local function erase(text)
  selected = Candidate("phrase", 0, #ctx.input, text)
  for _, delete in ipairs(deletes) do delete(ctx) end
end
local function check(code, expected, ...)
  ctx.input, ctx.caret_pos, seg._end = code, #code, #code
  local i, input, menu = 0, {...}, {}
  function yield(c) menu[#menu+1] = c.text end
  local function next_word()
    i = i + 1
    if input[i] then return Candidate("phrase", 0, #code, input[i]) end
  end
  learn.func({iter=function() return next_word end}, env)
  local got = table.concat(menu, "|")
  assert(got == expected, code .. ": " .. got .. " != " .. expected)
end

-- Windows 英文模式逐键输入，学到的写法不能和内置补全重复。
for b in ("Ifboard Ifboard "):gmatch(".") do press(win, b:byte()) end
ctx.ascii = false
local key = "ifboard \tIfboard"
assert(data[key] == "c=2 d=1 t=1")
check("ifb", "Ifboard", "ifboard", "IFBOARD")
check("ifboard", "Ifboard", "ifboard")
check("woyongifboard", "我用Ifboard|我|woyongifboard", "我")

-- 屏蔽立即阻止别名、词典、英文学词和混输，不会抹掉已学次数。打全可原样输入。
local block, clear, manual, local_en = "./ifb_learn_block.txt", "./ifb_learn_clear.txt", "./ifb_completions.txt", "./ifb_learn_en.txt"
files[manual] = "ib\tIFBOARD\n"
assert(learn.forget(Candidate("ifb_learn", 0, 3, "Ifboard")))
command(256)
assert(refreshes == 1 and learn.is_blocked("IFBOARD"))
learn.learn("Ifboard")
assert(data[key] == "c=2 d=1 t=1")
check("ifb", "", "Ifboard")
check("ib", "")
check("ifboard", "ifboard", "Ifboard", "ifboard")
check("woyongifboard", "我", "我")
files[block] = "# （已清空）\n"
command(256)
check("ifb", "Ifboard")
check("ib", "IFBOARD")

-- 老设备快照和本地文件即使再次出现也不能复活。仅版本相等的计数可以合并。
local rev = "1798900483000"
files[clear] = "\239\187\191ifboard\t"..rev.."\r\nifboard\t8\nIFBOARD\t1798900483999\nifboard\t9007199254740991\n"
files[local_en] = "Ifboard\t200\t1\nMyWidget\t3\t2\t0\nmywidget\t12\n"
data["ifboard~8 \tIFBOARD"] = "c=50 d=1 t=1"
command(256)
check("ifb", "")
check("myw", "MyWidget")
check("woyongmywidget", "我用MyWidget|我|woyongmywidget", "我")
assert(not learn.has_completion_prefix("ifb"))
assert(not learn.is_blocked("Ifboard"))
learn.learn("Ifboard")
local fresh = "ifboard~"..rev.." \tIfboard"
assert(data[fresh] == "c=1 d=1 t=1")
check("ifb", "")
files[local_en] = "Ifboard\t2\t3\t"..rev.."\n"
command(256)
assert(data[fresh] == "c=2 d=1 t=1")
check("ifb", "Ifboard")
assert(learn.has_completion_prefix("ifb"))

-- 多种大写同分时按字节序，手动指定的个人词条优先于学到的大小写，清除不改手动词。
learn.add("IFBOARD", 2)
check("ifb", "IFBOARD")
files[manual] = "IfBoard\nabc2\t隐藏短语\n"
command(256)
check("ifbo", "IfBoard", "ifboard")
check("ifboard", "IfBoard", "ifboard")
check("woyongifboard", "我用IfBoard|我|woyongifboard", "我")
files[clear] = "ifboard\t1798900484000\n"
command(256)
check("ifbo", "IfBoard")
assert(learn.has_completion_prefix("abc2"))
assert(learn.forget(Candidate("ifb_learn", 0, 4, "隐藏短语")))
assert(not learn.has_completion_prefix("abc2"))
check("abc2", "")
assert(files[manual] == "IfBoard\nabc2\t隐藏短语\n")
assert(not learn.forget(Candidate("ifb_learn", 0, 4, "多行\n短语")))

-- 安卓「清除学习记录」只向 Rime 放行一次。普通按键取消尚未使用的标记。
command(257)
erase("中国")
assert(not learn.is_blocked("中国"))
erase("中国")
assert(learn.is_blocked("中国"))
command(257)
press(android, 97)
erase("测试")
assert(learn.is_blocked("测试"))
