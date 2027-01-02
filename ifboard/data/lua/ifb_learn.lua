-- Ifboard: 自学习新词 + 个人补全词条（安卓与 Windows 共用）
--
-- · 中英文同码：完整英文和中文都有时，连续改选三次就交换首选语言。
-- · 学习：上屏的英文 / 字母数字词（词典里没有的也算，比如 Ifboard）记进用户库 ifb_learn.userdb，
--   打过两次以上，下次打出前几个字母就会出现在候选里（像 Gboard 那样补全）。
--   这个库和 Rime 自己的用户词库一样走同步（sync/<设备>/ifb_learn.userdb.txt），所以各端互通。
-- · 个人补全词条：用户目录里的 ifb_completions.txt（随设置同步），邮箱之类的内容，
--   打到前 4 个字母就出现在候选里。每行一条；也可以写「缩写 = 内容」或「缩写<Tab>内容」。
-- · 安卓英文键盘学到的词由 App 写进 ifb_learn_en.txt，这里定期导入用户库，好让它跟着同步。
-- · 清除学词用 ifb_learn_clear.txt 的版本隔离旧快照，屏蔽则只暂停推荐和学习。
--
-- 用法：engine/filters 里加 lua_filter@*ifb_learn（上屏学习也由它挂上）；
--       Windows 再在 ascii_composer 之前加 lua_processor@*ifb_learn_processor，学习英文模式下直接打出的词。

local M = {}
local order = require("ifb_candidates")
local mixed = require("ifb_mixed")

local DB_NAME = "ifb_learn"
local MIN_LEARNED_SHOW = 2   -- 打过几次才拿来补全
local MIN_PREFIX = 3         -- 学到的词：至少打几个字母才提示
local MIN_PREFIX_MANUAL = 4  -- 个人词条：至少打几个字母才提示
local MAX_WORD = 32
local CASE_WEIGHT = 4        -- 特意打的大写（Ifboard）只要有小写次数的四分之一，就按大写显示

M.refs = 0
M.db = nil
M.manual = {}           -- { {trigger=lower, value=text}, ... }
local forms = {}        -- 非别名的英文个人词条优先于学到的大小写
local revisions = {}    -- [小写词] = 最近一次清除的版本号
local revision_text, manual_text
M.manual_stamp = -1000
M.blocked = {}          -- { [lower] = true }
M.block_stamp = -1000
M.block_text = nil
M.import_stamp = -1000
M.import_text = nil

local function user_dir()
  local ok, dir = pcall(function() return rime_api.get_user_data_dir() end)
  if ok and dir and dir ~= "" then return dir end
  return "."
end

local function read_file(path)
  local f = io.open(path, "r")
  if not f then return nil end
  local s = f:read("*a")
  f:close()
  return s
end

-- ---------------------------------------------------------------- 全拼判断（纯拼音串不学，免得把没选字的拼音记成新词）

local pinyin = require("ifb_pinyin")

-- 整串能切成全拼音节（允许最后一个音节只打了一半，如 "nih"）
local function is_pinyin(s)
  local n = #s
  local ok = pinyin.boundaries(s, pinyin.syllables, 6)
  if ok[n] then return true end
  -- 末尾残缺音节：前面能切开，剩下 1~2 个字母是某个音节的开头
  for j = n - 1, math.max(n - 3, 1), -1 do
    if ok[j] then
      local tail = string.sub(s, j + 1)
      for syl in pairs(pinyin.syllables) do
        if string.sub(syl, 1, #tail) == tail then return true end
      end
    end
  end
  return false
end

local function valid_word(word)
  return #word >= 3 and #word <= MAX_WORD and word:match("^[a-zA-Z][a-zA-Z0-9'%-_]*$") ~= nil
end

local function learnable(word, schema_id)
  if not valid_word(word) then return false end
  local lower = string.lower(word)
  local has_upper = word ~= lower
  if string.match(schema_id or "", "^double_pinyin") or schema_id == "ifb_moqi_xh" then
    -- 双拼的编码两键一字，几乎任何偶数长度的小写串都可能是没选字的编码
    if not has_upper and #word % 2 == 0 and #word < 8 and not string.find(word, "%d") then return false end
  elseif not has_upper and is_pinyin(lower) then
    return false
  end
  return true
end
M.learnable = learnable

-- ---------------------------------------------------------------- 用户库

-- 首次清除以前沿用旧的 code。之后每次清除都换一个 code，避免 Rime 合并
-- 离线旧快照时用旧的较高次数覆盖从零开始的新次数。词条正文始终是原写法。
local function code_of(key)
  local rev = revisions[key]
  return rev and (key .. "~" .. rev) or key
end

local function parse_count(v)
  return tonumber(string.match(v or "", "c=(%-?%d+)")) or 0
end

local function pack(c) return string.format("c=%d d=1 t=1", c) end

local function open_db()
  if M.db and M.db:loaded() then return M.db end
  local ok, db = pcall(function() return LevelDb(DB_NAME) end)
  if not ok or not db then return nil end
  if not db:loaded() then
    local opened = pcall(function() return db:open() end)
    if not opened or not db:loaded() then return nil end
  end
  M.db = db
  return db
end

local prefixes, cached = {}, 0
local function close_db()
  prefixes, cached = {}, 0
  if M.db then
    -- 查询留下的游标要赶在关库之前回收掉。关了库再回收，游标会去碰已经没了的数据库，整个输入法跟着闪退
    collectgarbage()
    pcall(function() if M.db:loaded() then M.db:close() end end)
  end
  M.db = nil
end

-- ---------------------------------------------------------------- 共享屏蔽表（ifb_learn_block.txt）

local function reload_preferences(force)
  local now = os.time()
  if not force and M.block_stamp == now then return end
  M.block_stamp = now
  local clear = read_file(user_dir() .. "/ifb_learn_clear.txt")
  if clear ~= revision_text then
    revision_text, revisions = clear, {}
    for line in (clear or ""):gsub("^\239\187\191", ""):gmatch("[^\r\n]+") do
      local key, rev = line:match("^([^\t]+)\t(%d+)$")
      rev = tonumber(rev)
      if rev and valid_word(key) and key == key:lower() and rev > 0 and rev < 9007199254740991 then
        revisions[key] = math.max(revisions[key] or 0, rev)
      end
    end
    prefixes, cached, M.import_text = {}, 0, nil
  end
  local text = read_file(user_dir() .. "/ifb_learn_block.txt")
  if text == M.block_text then return end
  M.block_text = text
  local set = {}
  if text then
    text = string.gsub(text, "^\239\187\191", "")
    for line in string.gmatch(text, "[^\r\n]+") do
      local s = string.match(line, "^%s*(.-)%s*$")
      if s ~= "" and string.sub(s, 1, 1) ~= "#" then
        set[string.lower(s)] = true
      end
    end
  end
  M.blocked = set
  prefixes, cached, M.import_text = {}, 0, nil
end

local function is_blocked(word)
  if not word or word == "" then return false end
  return M.blocked[string.lower(word)] == true
end
M.is_blocked = is_blocked

-- 拼音中间的英文也用相同的学习次数和大小写权重。按前三键缓存有限的查询结果。
local function invalidate(word)
  prefixes[word:sub(1, MIN_PREFIX):lower()] = nil
end

function M.add(word, inc, at_least)
  if is_blocked(word) then return end
  local db = open_db()
  if not db then return end
  local key = code_of(word:lower()) .. " \t" .. word
  local c = math.max(0, parse_count(db:fetch(key)))
  local nc = c + (inc or 1)
  if at_least and at_least > nc then nc = at_least end
  if nc > 9999 then nc = 9999 end
  if nc ~= c then db:update(key, pack(nc)); invalidate(word) end
end

function M.learn(word, schema_id)
  -- Windows 英文直输不经过候选过滤器，记词前也要检查屏蔽和清除。
  reload_preferences(true)
  if is_blocked(word) then return end
  if learnable(word, schema_id) then M.add(word, 1) end
end

-- 前缀查学到的词；同一个词不同大小写合并计数，显示用次数最多的写法
local function lookup_learned(prefix, limit)
  local db = open_db()
  if not db then return {} end
  local groups, order = {}, {}
  local ok = pcall(function()
    local acc = db:query(prefix)
    local n = 0
    for k, v in acc:iter() do
      n = n + 1
      if n > 400 then break end
      local raw, phrase = string.match(k, "^(.-) \t(.+)$")
      local code = phrase and string.lower(phrase)
      if code and valid_word(phrase) and not M.blocked[code] and raw == code_of(code) then
        local c = parse_count(v)
        if c > 0 then
          local g = groups[code]
          if not g then
            g = { total = 0, best = phrase, bestw = 0 }
            groups[code] = g
            order[#order + 1] = code
          end
          g.total = g.total + c
          local w = phrase ~= code and c * CASE_WEIGHT or c
          if w > g.bestw or (w == g.bestw and phrase < g.best) then g.best = phrase; g.bestw = w end
        end
      end
    end
  end)
  if not ok then return {} end
  local out = {}
  for _, code in ipairs(order) do
    local g = groups[code]
    if g.total >= MIN_LEARNED_SHOW then
      out[#out + 1] = { text = forms[code] or g.best, total = g.total, exact = code == prefix }
    end
  end
  -- 完整匹配保留一个位置，否则两个更常用的长词就会挤掉它，无法再改选。
  table.sort(out, function(a, b)
    if a.exact ~= b.exact then return a.exact end
    if a.total == b.total then return a.text < b.text end
    return a.total > b.total
  end)
  while #out > limit do table.remove(out) end
  return out
end

local function mixed_words(prefix)
  if #prefix < MIN_PREFIX then return {} end
  if prefixes[prefix] then return prefixes[prefix] end
  if cached >= 128 then prefixes, cached = {}, 0 end
  local words = setmetatable({}, { __index = forms })
  for _, w in ipairs(lookup_learned(prefix, 64)) do words[w.text:lower()] = w.text end
  prefixes[prefix], cached = words, cached + 1
  return words
end

-- ---------------------------------------------------------------- 个人补全词条

local function reload_manual(force)
  local now = os.time()
  if not force and M.manual_stamp == now then return end
  M.manual_stamp = now
  local text = read_file(user_dir() .. "/ifb_completions.txt")
  if text == manual_text then return end
  manual_text, forms = text, {}
  prefixes, cached = {}, 0
  local list = {}
  if text then
    text = string.gsub(text, "^\239\187\191", "")
    for line in string.gmatch(text, "[^\r\n]+") do
      local s = string.match(line, "^%s*(.-)%s*$")
      if s ~= "" and string.sub(s, 1, 1) ~= "#" then
        -- 文件里一行一条，内容里的换行存成 U+2028，上屏时要是真的换行
        s = string.gsub(s, "\226\128\168", "\n")
        -- 「缩写<Tab>内容」或「缩写 = 内容」
        local trig, value = string.match(s, "^([^\t]-)%s*\t%s*(.+)$")
        if not trig then trig, value = string.match(s, "^(.-) = (.+)$") end
        if trig then trig = string.match(trig, "^%s*(.-)%s*$"); value = string.match(value, "^%s*(.-)%s*$") end
        if trig and trig ~= "" then
          list[#list + 1] = { trigger = string.lower(trig), value = value, alias = true }
        else
          local key = string.lower(s)
          list[#list + 1] = { trigger = key, value = s, alias = false }
          if valid_word(s) and not forms[key] then forms[key] = s end
        end
      end
    end
  end
  M.manual = list
end

-- 缩写：打全缩写、或打到 3 个字母以上；内容本身：打到前 4 个字母以上
local function lookup_manual(prefix)
  local out = {}
  for _, e in ipairs(M.manual) do
    local t = e.trigger
    local hit
    if e.alias then
      hit = t == prefix or (#prefix >= 3 and string.sub(t, 1, #prefix) == prefix)
    else
      hit = #prefix >= MIN_PREFIX_MANUAL and #t > #prefix and string.sub(t, 1, #prefix) == prefix
    end
    if hit and not is_blocked(e.value) then
      out[#out + 1] = e.value
      if #out >= 3 then break end
    end
  end
  return out
end

-- 安卓英文键盘已经区分了拼音与英文。第 3 列为时间，第 4 列为清除版本，旧版未写版本。
local function import_android(force)
  local now = os.time()
  if not force and M.import_stamp == now then return end
  M.import_stamp = now
  local text = read_file(user_dir() .. "/ifb_learn_en.txt")
  if text == M.import_text then return end
  M.import_text = text
  for line in string.gmatch(text or "", "[^\r\n]+") do
    local w, c, tail = string.match(line, "^([^\t]+)\t([^\t]+)(.*)$")
    local rev = (tail or ""):match("^\t[^\t]*\t([^\t]*)")
    if w and valid_word(w) and c:match("^%d+$") and (revisions[w:lower()] or 0) == tonumber(rev or "0") then
      M.add(w, 0, tonumber(c))
    end
  end
end

function M.refresh()
  reload_preferences(true)
  reload_manual(true)
  import_android(true)
end

-- Windows 输入数字时，由按键处理器和分段器一起检查。与实际补全共用相同的
-- 屏蔽、清除版本和最小次数，避免把数字选词键接走后却给不出候选。
function M.has_completion_prefix(prefix)
  if not prefix or #prefix < 2 or #prefix > MAX_WORD or not prefix:match("^[%a][%w%-_'@%.]*$") then return false end
  reload_preferences(false)
  reload_manual(false)
  if #lookup_manual(prefix) > 0 then return true end
  return #prefix >= MIN_PREFIX and (forms[prefix] and not is_blocked(prefix) or #lookup_learned(prefix, 1) > 0)
end

-- ---------------------------------------------------------------- 常用英文词的使用频率（补全排序用，第一次用到才读）

-- 同样前两个字母的词放在一个字符串里，不拆成一万多个小对象：
-- 雾凇的 force_gc 每按一键就整理一次内存，表大了每键会多花 1 毫秒以上
local rank = nil
local function word_rank(word)
  if rank == nil then
    rank = {}
    local ok, text = pcall(require, "ifb_en_rank")
    if ok and type(text) == "string" then
      for head, words in string.gmatch(text, "(%a['%a]):([^\n]+)") do rank[head] = words end
    end
    package.loaded["ifb_en_rank"] = nil  -- 原文用不着了，别占内存
  end
  local words = rank[string.sub(word, 1, 2)]
  if not words then return nil end
  local _, last = string.find(words, " " .. word .. "=", 1, true)
  return last and tonumber(string.match(words, "^%d+", last + 1)) or nil
end

local UNRANKED = 60      -- 不在常用词表里的词
local PER_LETTER = 3     -- 每多一个没打出来的字母减这么多分
local MAX_SORT = 40      -- 一次最多拿这么多个英文补全来排
local EMOJI_AFTER = 3    -- 表情排在第几个候选之后（不让它把常用字词挤到后面）
local EXACT_EN = 110     -- 双拼里打全了一个这么常用的英文词，就不让生僻的中文组合压在前面

-- 常用词表里没有的（专有名词、词组）同分，保持词典给的先后
local function en_score(word, typed)
  local r = word_rank(word)
  return r and math.max(r - PER_LETTER * math.max(#word - typed, 0), UNRANKED + 1) or UNRANKED
end

local function is_ascii(text) return not string.find(text, "[\128-\255]") end
-- 汉字（含扩展区）；表情、符号不算
local function has_hanzi(text)
  return string.find(text, "[\227-\233][\128-\191][\128-\191]") ~= nil
    or string.find(text, "\240[\160-\179][\128-\191][\128-\191]") ~= nil
end
local function is_emoji(cand) return cand.type == "simplified" and not has_hanzi(cand.text) end
local function is_double_pinyin(id) return string.match(id or "", "^double_pinyin") ~= nil end

local function commit_count(cand)
  local ok, n = pcall(function()
    local ph = cand:get_genuine():to_phrase()
    return ph and ph.entry.commit_count or 0
  end)
  return ok and n or 0
end

-- 被忘记的词：中文词整个不出现；英文词只是不再拿来补全，完整打出来时仍然给
local function is_forgotten(text, lowcode)
  local low = string.lower(text)
  if not M.blocked[low] then return false end
  if is_ascii(text) then return low ~= lowcode end
  return utf8.len(text) ~= 1
end

-- ---------------------------------------------------------------- 过滤器

-- 忘了切中文、在英文键盘上连打几次 nihc，也会被学成词；整串能打出中文时不让它挤掉中文首选
local function is_full_chinese(cand, e)
  return cand._end == e and has_hanzi(cand.text)
end

-- 同一方案、同一串编码，连续改选三次才换首选。只记首选语言和连续改选次数，
-- 放在 LevelDB 的元数据区，不让它混入英文前缀查询或学词列表。
local SWITCH_AFTER = 3
local function read_choice(schema, code)
  local key = "\1/ifb_choice/" .. (schema or "") .. "/" .. code_of(code)
  local value = M.db and M.db:fetch(key) or ""
  local lang, count = value:match("^([ce])(%d+)$")
  return { key = key, code = code, lang = lang, count = tonumber(count) or 0 }
end

local function record_choice(ctx, choice, text)
  if not choice or not choice.lang or not M.db or ctx.input ~= choice.code then return end
  local seg = ctx.composition:back()
  if not seg or seg.start ~= 0 or seg._end ~= #choice.code then return end
  local cand = seg:get_selected_candidate()
  if not cand or cand.text ~= text or cand._end ~= seg._end then return end
  local lang
  if string.lower(text) == choice.code then
    lang = "e"
  elseif cand.type ~= "ifb_learn" and has_hanzi(text) then
    lang = "c"
  else
    return
  end
  if lang == choice.lang and choice.count == 0 then return end
  local count = lang == choice.lang and 0 or choice.count + 1
  if count >= SWITCH_AFTER then
    choice.lang, count = lang, 0
  end
  M.db:update(choice.key, choice.lang .. count)
end

local function rank(input, env, yield)
  local ctx = env.engine.context
  local code = ctx.input or ""
  local lowcode = string.lower(code)
  local seg = ctx.composition:back()
  local schema_id = env.engine.schema and env.engine.schema.schema_id or nil
  local s, e = 0, 0
  local manual, learned, exact = nil, nil, nil   -- 个人词条 / 学到的补全 / 学到的、已经打全的词
  local ambiguous = false
  local seen = {}
  local function reserve(text)
    local key = valid_word(text) and text:lower() or text
    if seen[key] then return false end
    seen[key] = true
    return true
  end
  local plain = false     -- 整串是一个分段，没有选过字
  env.choice = nil

  if seg then s, e = seg.start, seg._end end
  if seg and s == 0 and e == #code and #code >= 2 and #code <= MAX_WORD
      and string.match(code, "^[%a][%w%-_'@%.]*$") then
    plain = true
    reload_manual(false)
    import_android(false)
    if forms[lowcode] and not is_blocked(lowcode) then
      exact = forms[lowcode]
      ambiguous = not learnable(exact, schema_id)
      reserve(exact)
    end
    for _, v in ipairs(lookup_manual(lowcode)) do
      if reserve(v) then
        manual = manual or {}
        manual[#manual + 1] = v
      end
    end
    if #lowcode >= MIN_PREFIX then
      for _, w in ipairs(lookup_learned(lowcode, 2)) do
        if reserve(w.text) then
          if w.exact then
            exact = w.text
            ambiguous = not learnable(w.text, schema_id)
          else
            learned = learned or {}
            learned[#learned + 1] = w.text
          end
        end
      end
    end
  end

  local choice
  if plain and #code >= MIN_PREFIX and code:match("^%l+$") and not is_blocked(code) then
    choice = read_choice(schema_id, code)
  end
  -- 老版本没有分编码的记录，先参考中文词的历史上屏次数；有新记录后只看本编码。
  local function chinese_first(cand, default_chinese)
    if not choice then return default_chinese end
    if not choice.lang then
      choice.lang = (default_chinese or commit_count(cand) >= SWITCH_AFTER) and "c" or "e"
    end
    env.choice = choice
    return choice.lang == "c"
  end

  local function emit(list)
    for _, t in ipairs(list) do yield(Candidate("ifb_learn", s, e, t, "")) end
  end
  local function emit_comps()
    if exact then emit({ exact }); exact = nil end
    if manual then emit(manual); manual = nil end
    if learned then emit(learned); learned = nil end
  end

  -- 表情：先放着，等后面有了几个字词再给
  local held, since = {}, 0
  local function release()
    for _, c in ipairs(held) do yield(c) end
    held, since = {}, 0
  end

  local raw
  local function mix(top)
    if s ~= 0 or e ~= #code or not seg then return end
    local text, preedit, promote = mixed.suggest(env, code, top, mixed_words, word_rank, is_blocked)
    if not text and (top or not mixed.supported(schema_id) or not mixed.numeric(code)) then return end
    if not is_blocked(code) and reserve(code) then
      raw = Candidate("ifb_raw", s, e, code, "")
      raw.preedit = code
    end
    if not text or seen[text] then return end
    seen[text] = true
    local c = Candidate("ifb_mixed", s, e, text, "")
    c.preedit = preedit
    -- 手动分词仍应生效，即使用户词典学过不带分词符的整句。
    local reserved = top and (top.type == "ifb_codes" or top.type == "user_phrase" and not code:find("'"))
    return c, promote and not reserved
  end

  local first, starts_chinese = true, false
  local function put(cand)
    if #held > 0 and (since >= EMOJI_AFTER or cand._end < held[1]._end) then release() end
    if is_emoji(cand) and not first then
      if #held == 0 then since = 1 end  -- 它自己的那个字词算第一个
      held[#held + 1] = cand
      return
    end
    if first then
      first = false
      starts_chinese = is_full_chinese(cand, e)
      -- 学到的词放哪儿：
      --   首选是能盖住整串的中文 → 完整英文按改选习惯排序，补全仍在中文后面；
      --   首选就是完整打出的英文词 → 排在它后面；
      --   首选只是词典里的英文补全（ipho → iPhone 18 Pro）→ 自己常打的排最前
      if exact and not (starts_chinese and chinese_first(cand, ambiguous)) then
        emit({ exact })
        exact = nil
      end
      if learned and not starts_chinese and string.lower(cand.text) ~= lowcode then
        emit(learned)
        learned = nil
      end
      local alt, promote = mix(cand)
      if alt and promote then yield(alt) end
      if not alt and env.sentence and s == 0 and e == #code and has_hanzi(cand.text) and cand.type ~= "ifb_codes" then
        local text, promote = env.sentence(env, code, cand, is_blocked)
        if text and not seen[text] and text ~= cand.text then
          seen[text] = true
          local fix = Candidate("ifb_sentence", s, e, text, "")
          fix.preedit = cand._end == e and cand.preedit or code
          if promote then yield(fix) else yield(cand); cand = fix end
        end
      end
      yield(cand)
      if alt and not promote then yield(alt) end
      if raw then yield(raw) end
      emit_comps()
    else
      -- 中文原本就在前面时，等词典真的给出同码英文再记改选，不用提前取整页。
      if choice and not env.choice and starts_chinese and cand._end == e and string.lower(cand.text) == code then
        choice.lang = choice.lang or "c"
        env.choice = choice
      end
      yield(cand)
    end
    if #held > 0 then since = since + 1 end
  end

  -- 连续的英文补全按常用程度排（词典里是按字母多少排的，under 会落在 undef 后面）
  local buf, sorted = {}, 0
  local function flush()
    if #buf == 0 then return end
    if #buf > 1 then
      table.sort(buf, function(a, b)
        if a.score ~= b.score then return a.score > b.score end
        return a.i < b.i
      end)
    end
    for _, b in ipairs(buf) do put(b.cand) end
    buf = {}
  end

  local function take(cand)
    local text = cand.text
    if seen[text] or (valid_word(text) and seen[text:lower()]) then return end
    if next(M.blocked) then
      if is_forgotten(text, lowcode) then return end
      -- 打全了已屏蔽的英文时只允许原样输入，不把词典大小写当作推荐。
      if is_blocked(text) and text:lower() == lowcode then
        cand = Candidate("ifb_raw", s, e, code, "")
        cand.preedit = code
        reserve(code)
      end
      -- 词忘掉了，跟着它出来的表情也不留
      if is_emoji(cand) and is_forgotten(cand:get_genuine().text, lowcode) then return end
    end
    if plain and sorted < MAX_SORT and cand.type == "completion" and is_ascii(text) then
      sorted = sorted + 1
      local w = string.lower(text)
      buf[#buf + 1] = { cand = cand, i = sorted,
        score = en_score(w, #code) }
      if sorted >= MAX_SORT then flush() end
      return
    end
    flush()
    put(cand)
  end

  -- 词典里的完整英文也遵循同一偏好。只在首项是英文或需要前移英文时预读，
  -- 最多找十项，不把部分匹配的中文、英文补全当作竞争项。
  if choice and not exact then
    local common = #code >= 5 and #code % 2 == 1 and is_double_pinyin(schema_id)
        and (word_rank(lowcode) or 0) >= EXACT_EN
    local head, cn, en = {}, nil, nil
    for cand in input:iter() do
      head[#head + 1] = cand
      if not en and cand._end == e and string.lower(cand.text) == code then en = #head end
      if not cn and is_full_chinese(cand, e) and not is_forgotten(cand.text, code) then cn = #head end
      if (cn and en) or #head >= 10 then break end
      if #head == 1 then
        local promote_english = cn and (common or choice.lang == "e")
        if not en and not promote_english then break end
      end
    end
    if cn and en then
      local at = chinese_first(head[cn], cn == 1 and not common) and cn or en
      if at > 1 then table.insert(head, 1, table.remove(head, at)) end
    end
    for _, cand in ipairs(head) do take(cand) end
  end
  for cand in input:iter() do take(cand) end
  flush()
  -- 型号由分段器合为一段，可能没有原生词典候选。
  if first then
    local alt = mix(nil)
    if alt then yield(alt) end
  end
  emit_comps()
  if first and raw then yield(raw) end
  release()
end

local function filter(input, env)
  local ctx = env.engine.context
  local split = ctx:get_property("ifb_split")
  if split and split ~= "" then
    for _, cp in utf8.codes(split) do
      yield(Candidate("ifb_char", 0, #ctx.input, utf8.char(cp), ""))
    end
    return
  end
  -- 管理页面和跨端同步可能刚改过词表。新词首键立即检查，连续按键每秒至多一次。
  reload_preferences(#ctx.input == 1)
  local put, finish = order.output(env, is_blocked)
  rank(input, env, put)
  if finish then finish() end
end

function M.add_phrase(code, text)
  local trigger = code:lower():gsub("[^a-z0-9]", "")
  if #trigger == 1 then trigger = trigger .. trigger end
  if #trigger < 2 then return false end
  reload_manual(true)
  for _, m in ipairs(M.manual) do
    if m.trigger == trigger and m.value == text then return true end
  end
  local path = user_dir() .. "/ifb_completions.txt"
  local old = read_file(path) or ""
  local f = io.open(path, "ab")
  if not f then return false end
  local ok = f:write(old ~= "" and old:sub(-1) ~= "\n" and "\n" or "", trigger, "\t", text, "\n")
  local closed = f:close()
  if not ok or not closed then return false end
  reload_manual(true)
  return true
end

function M.adjust(env, op, index, extra)
  return order.act(env, M, op, index, extra)
end

-- ---------------------------------------------------------------- 忘记候选词
--
-- 安卓长按候选「忘记词汇」、电脑按 Ctrl+Delete 都会走到 Rime 的 delete_notifier：
--   · 自己打过的中文词：清掉学习记录（Rime 自己做），回到词库原来的位置；
--   · 词库自带的中文词、英文词、常用语、表情：记进共享屏蔽表，恢复后沿用原来的学习记录；
--   · 单字：不屏蔽，只清学习记录，免得某个字再也打不出来。
-- Rime 的词典会在我们之后收到同一个通知并重排候选，所以要由处理器（先于词典创建）来挂这个回调。

local BLOCK_HEADER = "# Ifboard 已屏蔽的词（安卓与电脑共用，随设置同步）\n"
  .. "# 每行一个词（不区分大小写），列入后不再出现在候选里，也不会再重新学习。\n"

-- 选中的序号指到这里，词典就找不到选中的候选
local HIDDEN_INDEX = 2000

local function block_word(text)
  -- 屏蔽表一行一个词，不能把多行短语拆成多个无关的屏蔽项。
  if text:find("[%c]") or text:match("^%s*#") then return false end
  local low = string.lower(text)
  reload_preferences(true)
  if M.blocked[low] then return true end
  local path = user_dir() .. "/ifb_learn_block.txt"
  local old = M.block_text or ""
  local prefix = old == "" and BLOCK_HEADER or old:sub(-1) ~= "\n" and "\n" or ""
  local f = io.open(path, "ab")
  if not f then return false end
  local written = f:write(prefix, low, "\n")
  local closed = f:close()
  if not written or not closed then return false end
  reload_preferences(true)
  return is_blocked(text)
end

-- 返回 true 表示已经处理完，不用再交给 Rime 的词典
function M.forget(cand)
  local text = cand and cand.text or ""
  if text == "" then return false end
  if not is_emoji(cand) and not is_ascii(text) then
    if commit_count(cand) > 0 or cand.type == "sentence" or utf8.len(text) == 1 then return false end
  end
  return block_word(text)
end

-- 处理器（先于词典创建）挂这个：词典收到通知时看不到菜单，表情、英文词背后那个字的学习记录就不会被连累
function M.on_delete_first(ctx, clear_only)
  M.delete_handled = false
  if clear_only or not ctx:has_menu() then return end
  local seg = ctx.composition:back()
  local cand = seg and seg:get_selected_candidate()
  if not cand then return end
  local ok, handled = pcall(M.forget, cand)
  if not ok or not handled then return end
  M.delete_handled = true
  seg.selected_index = HIDDEN_INDEX
end

-- 过滤器（后于词典创建）挂这个：重新出一遍候选
local function on_delete_last(env, ctx)
  if not M.delete_handled then return end
  M.delete_handled = false
  env.choice = nil
  ctx:refresh_non_confirmed_composition()
end

local function on_commit(env, ctx)
  if ctx:get_property("ifb_split") ~= "" then ctx:set_property("ifb_split", "") end
  local seg = ctx.composition:back()
  local cand = seg and seg:get_selected_candidate()
  if cand and (cand.type == "ifb_raw" or cand.type == "ifb_mixed") then return end
  local text = ctx:get_commit_text()
  if not text or text == "" then return end
  local schema = env.engine.schema and env.engine.schema.schema_id or nil
  -- 整段上屏的英文 / 字母数字词
  local word = string.match(text, "^%s*(%a[%w'%-_]*)%s*$")
  if word then M.learn(word, schema) end
  record_choice(ctx, env.choice, text)
end

local function init(env)
  -- 安卓雾凇和小鹤继续使用带触点的 TypoCorrector，其余拼音方案走当前引擎。
  -- Windows 跟随拼写纠错开关。朙月的过滤器只在启用时插到繁简转换之前。
  local schema = env.engine.schema
  local mobile = package.loaded["ifb_forget"]
  env.mixed_space = not mobile and schema.config and schema.config:get_bool("ifboard/mixed_space") ~= false
  if env.name_space == "ifb_sentence"
      or (mobile and schema.schema_id ~= "rime_ice" and schema.schema_id ~= "double_pinyin_flypy")
      or (package.loaded["ifb_learn_processor"] and schema.config:get_bool("translator/enable_correction")) then
    env.sentence = require("ifb_sentence")
  end
  M.refs = M.refs + 1
  open_db()
  M.refresh()
  env.ifb_conn = env.engine.context.commit_notifier:connect(function(ctx)
    pcall(on_commit, env, ctx)
  end)
  env.ifb_del = env.engine.context.delete_notifier:connect(function(ctx)
    pcall(on_delete_last, env, ctx)
  end)
end

local function fini(env)
  if env.ifb_conn then env.ifb_conn:disconnect() end
  env.ifb_conn = nil
  if env.ifb_del then env.ifb_del:disconnect() end
  env.ifb_del = nil
  M.refs = M.refs - 1
  if M.refs <= 0 then
    M.refs = 0
    close_db()
  end
end

M.init = init
M.func = filter
M.fini = fini
return M
