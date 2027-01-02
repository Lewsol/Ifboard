-- 中文模式下额外给出整句混输候选。分段只读原编码，不重新向引擎发键。
local pinyin = require("ifb_pinyin")
local M = {}
local LIMIT = 64

function M.supported(id)
  return id and (id == "rime_ice" or id:match("^double_pinyin") ~= nil)
end

-- 补充英文扩展词典中没有的常用缩写、品牌和型号词干。
local names = {}
local models = {}
-- 双字母缩写很容易跨音节误匹配（如 yong 的 ng、chifna 的 fn）。
local short = {}
for key in ("ai pc qq ui ux id ip vr ar tv ok ps js go it"):gmatch("%S+") do
  short[key] = true
  names[key] = key == "go" and "Go" or key:upper()
end
for word in ("App WiFi Ifboard Python Java Rust Docker Apple Mac Excel Word Google Microsoft WeChat"):gmatch("%S+") do
  names[word:lower()] = word
end
for word in ("iPhone iPad Pixel Mate Galaxy Windows Android iOS PS RTX GTX GPT ChatGPT MacBook"):gmatch("%S+") do
  models[word:lower()] = word
  names[word:lower()] = word
end
local suffix = { pro="Pro", max="Max", promax="Pro Max", plus="Plus", mini="Mini", ultra="Ultra", air="Air" }

-- 雾凇的英文扩展词典含产品名、缩写和型号。只收录编码与原词逐字相符的条目，
-- 忽略别名和联想（如 iPhone 不能扩写成 iPhone 18 Pro）。两端词典目录不同。
local loaded = false
local function load_names()
  if loaded then return end
  loaded = true
  local path = "/en_dicts/en_ext.dict.yaml"
  local f = io.open(rime_api.get_user_data_dir()..path)
      or io.open(rime_api.get_shared_data_dir()..path)
  if not f then return end
  for line in f:lines() do
    local text, code = line:match("^([%a][%w ]*)\t(%w+)")
    if code and #code >= 2 and #code <= 32 and text:gsub(" ", ""):lower() == code:lower() then
      local key = code:lower()
      if not names[key] then names[key] = text end
    end
  end
  f:close()
end

-- 只接受拼音、英文和数字中的小数点，不接管邮箱、网址或引擎的特殊命令。
local function plain(code)
  return not code:find("[^%w';.]") and not code:match("^%.") and not code:find("%D%.")
end

-- 型号后的数字留在组字内。单独的 v1 仍打开符号表，接着输入小数点才转成版本号。
local function number_prefix(code)
  local s = code:lower()
  if s:match("'%d*%.?%d*$") or s:match(".v[%d.]*$") or s:match("^v%d+%.[%d.]*$") then return true end
  local stem, digits = code:match("^(.-)(%d*)$")
  if #digits >= 4 then return false end
  -- 显式分词或大写的自定义型号，如 wo'x100'ni、woyongX100。保留 Rime 的 R、N 等命令。
  if stem:match("'%a+$") or (stem:match("%u+$") and not stem:match("^[RNUV]$")) then return true end
  stem = stem:lower()
  for k in pairs(models) do
    if stem:sub(-#k) == k then return true end
  end
  return false
end

function M.numeric(code)
  local start = code:find("%d")
  return start and #code <= LIMIT and plain(code)
      and (number_prefix(code:sub(1,start-1)) or code:match("^v%d+%."))
end

function M.push(env, key, literal)
  local k = literal or key.keycode
  if k ~= 46 and (k < 48 or k > 57) then return false end
  if key:release() or key:ctrl() or key:alt() or key:super() or key:shift() then return false end
  local ctx = env.engine.context
  local code = ctx.input
  if not code or #code == 0 or #code >= LIMIT or ctx.caret_pos ~= #code
      or not M.supported(env.engine.schema.schema_id) or ctx:get_option("ascii_mode")
      or ctx:get_option("traditionalization") or ctx:get_option("search_single_char")
      or not plain(code) or ctx:get_property("ifb_split") ~= "" then return false end
  local seg = ctx.composition:back()
  if not seg or seg.start ~= 0 or seg._end ~= #code or seg.selected_index ~= 0 then return false end
  local s = code:lower()
  if k == 46 then
    if not (s:match("'%d+$") or s:match("v[%d.]*%d$")) then return false end
  elseif not number_prefix(code) then
    return false
  elseif s:match("'%a+$") and not s:match("'v$") then
    -- 分词符也用来划分普通拼音，xi'an、wo'ai'ni 后仍可按数字选字。
    local marked = s:match("'(%a+)$")
    local map = pinyin.layout(env)
    if map and not models[marked] and pinyin.complete(marked,map) then return false end
  elseif s:match(".v$") and not s:match("'v$") then
    -- banben + v1 可继续输入版本号，nv、lv 或双拼中完整的键对仍然按数字选字。
    local map = pinyin.layout(env)
    if not map or not pinyin.complete(s:sub(1,-2),map) then return false end
  end
  ctx:push_input(string.char(k))
  return true
end

-- 将一段键码还原成英文。手动打出的大写、常用写法优先于词典。
local function english(raw, personal, rank, explicit)
  local s = raw:lower()
  local text = personal[s] or names[s]
  if not text and s:find("%d") then
    local base, digits, tail = s:match("^(%a+)(%d+)(%a*)$")
    if models[base] and (tail == "" or suffix[tail]) then
      text = models[base].." "..digits..(tail == "" and "" or " "..suffix[tail])
    elseif s:match("^v?%d[%d.]*$") or raw:match("^%u+%d+$") then
      text = raw
    end
  end
  if text then
    if raw ~= s and text:gsub(" ", "") ~= raw then text = raw end
    return text, text ~= s or personal[s] ~= nil or s:find("%d") ~= nil
  end
  if explicit or raw:match("^%u%u+$") then return raw, true end
  if rank and #s >= 4 and rank(s) then return raw, false end
end

-- 在完整音节边界上同时保留纯中文路径和已经混入英文的路径。
-- 合并连续音节后才查中文，通常只需一到两次 script_translator 查询。
local function split(code, map, learned, rank, blocked)
  local n = #code
  -- 能完整分音时只试专名、缩写和个人词，省去逐段扫描常用英文词表。
  if code:match("^%l+$") and pinyin.complete(code,map) then rank = nil end
  local cn, mix = { [0] = { cost=0 } }, {}
  local function add(paths, at, prev, from, text, cost, explicit, strong)
    local score = prev.cost + cost
    if paths[at] and paths[at].cost <= score then return end
    paths[at] = { cost=score, prev=prev, from=from, to=at, text=text,
      explicit=explicit or prev.explicit, strong=strong or prev.strong }
  end
  for i = 0,n-1 do
    if cn[i] or mix[i] then
      local a = code:sub(i+1,i+1) == "'" and i+1 or i
      for j = a+1,math.min(a+map.size,n) do
        if map.syl[code:sub(a+1,j)] then
          if cn[i] then add(cn,j,cn[i],a,nil,1) end
          if mix[i] then add(mix,j,mix[i],a,nil,1) end
        end
      end
      local prev = mix[i] and mix[i].explicit and mix[i] or cn[i] or mix[i]
      if not prev.text or a ~= i then
        local stop = (code:find("'",a+1,true) or n+1)-1
        local personal = learned(code:sub(a+1, math.min(stop,a+3)):lower())
        for j = a+2,math.min(a+32,stop) do
          local manual = (i == 0 or a > i) and j == stop and (i > 0 or j < n)
          local raw = code:sub(a+1,j)
          local literal = manual and (#raw >= 3 or i > 0 and j < n) and not pinyin.complete(raw,map)
          local text, strong = english(raw, personal, rank, literal)
          if text and (#raw >= 3 or short[raw] or raw:find("[%u%d]") or manual)
              and not blocked(text) and not blocked(raw) then
            -- 长专名优先于拆开的短词。分词符只规定边界，不写入结果。
            local cost = (manual and 1 or strong and 6 or 9) - #raw * 0.1
            add(mix,j,prev,a,text,cost,manual,strong)
          end
        end
      end
    end
  end
  local best = mix[n]
  if not best or (cn[n] and not best.strong) then return end
  return best, not cn[n] or best.explicit
end

local function chinese(env, part, blocked, top)
  local c = pinyin.query(env, part.raw)
  if not c or blocked(c.text) then return end
  -- 英文切走后，单独的前文可能被重新造句。原句的前缀若也能由完整词
  -- 接上末字，就沿用它（例如「我在」+「用」，避免断开后变成「我再用」）。
  if not part.prefix or c.type ~= "sentence" or utf8.len(c.text) < 3 then return c.text end
  local stem = part.raw:sub(1,-#part.last-1):gsub("'$", "")
  local head = pinyin.query(env, stem)
  if not head or head.type == "sentence" or utf8.len(head.text) ~= utf8.len(c.text)-1
      or blocked(head.text) then return c.text end
  local word = pinyin.query(env, part.last)
  if not word or utf8.len(word.text) ~= 1 then return c.text end
  local text = head.text..word.text
  if blocked(text) or (top and top.text:sub(1,#text) ~= text) then return c.text end
  return text
end

function M.suggest(env, code, top, learned, rank, blocked)
  local ctx, schema = env.engine.context, env.engine.schema
  if #code < 3 or #code > LIMIT or ctx.caret_pos ~= #code or not M.supported(schema.schema_id)
      or not plain(code) or code:sub(-1) == "'" or code:find("''",1,true)
      or ctx:get_option("ascii_mode") or ctx:get_option("traditionalization")
      or ctx:get_option("search_single_char") then return end
  if top and top._end == #code and top.text:lower():gsub(" ", "") == code:lower() then return end
  load_names()
  local map = pinyin.layout(env)
  if not map then return end
  local path, promote = split(code, map, learned, rank, blocked)
  if not path then return end
  local segments, han = {}, false
  while path.prev do
    local part = { text=path.text, last=code:sub(path.from+1,path.to) }
    local stop = path.to
    if not part.text then
      han = true
      while path.prev.prev and not path.prev.text do path = path.prev end
    end
    part.raw, part.prefix = code:sub(path.from+1,stop), path.from == 0
    table.insert(segments,1,part)
    path = path.prev
  end
  if not han and not code:match("%d") then return end
  if top and top._end < #code then top = nil end
  local out, shown = {}, {}
  for i, part in ipairs(segments) do
    local text = part.text or chinese(env,part,blocked,top)
    if not text then return end
    local space = i > 1 and (env.mixed_space or part.text and segments[i-1].text)
    out[i], shown[i] = space and " "..text or text, part.raw
  end
  -- 安卓在提交时按当前输入框和混排开关决定是否补空格。
  local text = table.concat(out)
  if text == code or blocked(text) or (top and top.text == text) then return end
  return text, table.concat(shown," "), promote
end

return M
