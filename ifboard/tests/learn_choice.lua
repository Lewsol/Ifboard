-- 在仓库根目录运行 lua ifboard/tests/learn_choice.lua（Lua 5.3+）。
-- 用内存词库驱动实际的候选过滤器和上屏回调，不读写个人词库。
local data = {}
local db = {}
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
function Candidate(kind, start, stop, text)
  return { type = kind, start = start, _end = stop, text = text }
end

package.path = "ifboard/data/lua/?.lua;" .. package.path
rime_api = { get_user_data_dir = function() return "." end }
local learn = dofile("ifboard/data/lua/ifb_learn.lua")
package.preload.ifb_en_rank = function() return "th: there=150" end
local commit, selected
local seg = { start = 0, get_selected_candidate = function() return selected end }
local ctx = {
  get_property = function() return "" end,
  composition = { back = function() return seg end },
  get_commit_text = function() return selected.text end,
  commit_notifier = { connect = function(_, cb) commit = cb end },
  delete_notifier = { connect = function() end },
}
local schema = { schema_id = "double_pinyin" }
local env = { engine = { context = ctx, schema = schema } }
local open = io.open
io.open = function() return nil end
learn.init(env)

local function menu(code, words, expected, pick, history)
  ctx.input, seg._end = code, #code
  local i, results, texts = 0, {}, {}
  local function next_word()
    i = i + 1
    if not words[i] then return end
    local c = Candidate("phrase", 0, #code, words[i])
    function c:get_genuine() return self end
    function c:to_phrase() return { entry = { commit_count = history or 0 } } end
    return c
  end
  function yield(c)
    results[#results + 1], texts[#texts + 1] = c, c.text
  end
  learn.func({ iter = function() return next_word end }, env)
  local actual = table.concat(texts, " ")
  assert(actual == expected, code .. ": " .. actual .. " != " .. expected)
  if pick then
    selected = assert(results[pick])
    commit(ctx)
  end
end

learn.add("KEY", 2)
local words = { "可以", "科研", "key" }
local en, cn = "KEY 可以 科研", "可以 KEY 科研"
menu("key", words, cn, nil, 50) -- 升级前已选过很多次
menu("key", words, en, 2)
menu("key", words, en, 2)
menu("key", words, en, 1) -- 中途改回，重新计数
for _ = 1, 3 do menu("key", words, en, 2) end
menu("keyi", { "可以" }, "可以")
schema.schema_id = "double_pinyin_flypy"
menu("key", words, en)
schema.schema_id = "double_pinyin"
for _ = 1, 3 do menu("key", words, cn, 2, 50) end
menu("key", words, en, nil, 50)

-- 同前缀的高频长词、个人短语都不能改变完整匹配的偏好。
learn.add("keyboard", 100)
learn.add("keynote", 80)
learn.manual = { { trigger = "key", value = "快捷短语", alias = true } }
for _ = 1, 3 do menu("key", words, "KEY 可以 快捷短语 keyboard 科研", 3) end
learn.manual = {}
menu("key", words, "KEY 可以 keyboard 科研")
menu("keyb", { "课本" }, "课本 keyboard")

-- 词典英文原本在首位，或从第二位开始被选并成为学到的英文。
for _ = 1, 3 do menu("cat", { "cat", "餐厅" }, "cat 餐厅", 2) end
menu("cat", { "cat", "餐厅" }, "餐厅 cat")
for _ = 1, 3 do menu("dog", { "动感", "dog" }, "动感 dog", 2) end
menu("dog", { "动感", "dog" }, "dog 动感")

-- 即使共享一个中文词，两个编码的改选记录也应当独立。
learn.add("KEYI", 2)
menu("keyi", { "可以" }, "可以 KEYI", nil, 50)
menu("key", words, "KEY 可以 keyboard 科研", nil, 50)

-- 保留双拼常用英文的默认优先级，改选后允许中文超过它。
local common = { "特好", "there" }
menu("there", common, "特好 there", nil, 3)
for _ = 1, 3 do menu("there", common, "there 特好", 2) end
menu("there", common, "特好 there")
io.open = open
