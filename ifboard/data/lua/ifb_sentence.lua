-- 只查不能完整分音的长句。沿用当前 script_translator 的词库、用户词频和
-- 造句模型，不向正在编辑的 context 发送按键或改写 input。
local qwerty = {"qwertyuiop","asdfghjkl","zxcvbnm"}
local compact = {
  t9 = {" 23","456","789"},
  ifb_pinyin_14 = {"qetuo","adgjl","zcbm"},
  ifb_pinyin_18 = {"qwryuip","asfhjl","zxvbm"},
}

local function keyboard(rows)
  local pos, keys, neighbors = {}, "", {}
  for row, chars in ipairs(rows) do
    for i = 1,#chars do
      local c = chars:sub(i,i)
      if c ~= " " then
        keys = keys..c
        pos[c] = { i + (#rows[1] - #chars) * 0.5, row }
      end
    end
  end
  for c, p in pairs(pos) do
    neighbors[c] = {}
    for key, q in pairs(pos) do
      if key ~= c and (p[1]-q[1])^2 + (p[2]-q[2])^2 <= 1.25 then
        table.insert(neighbors[c], key)
      end
    end
  end
  return keys, neighbors
end

-- 按方案的实际拼写运算生成完整音节，跳过简拼、模糊音和纠错规则。
-- 例如「今」在自然码是 jn，小鹤是 jb。缓存跟随当前过滤器，切换方案时重建。
local function layout(schema, syllables, double)
  local id, config = schema.schema_id, schema.config
  local rows = compact[id] or qwerty
  if double and (config:get_string("speller/alphabet") or ""):find(";") then
    rows = {qwerty[1], qwerty[2]..";", qwerty[3]}
  end
  local keys, neighbors = keyboard(rows)
  local projection, digits
  local aliases = {}
  if id == "t9" then
    digits = {}
    for i, group in ipairs({"abc","def","ghi","jkl","mno","pqrs","tuv","wxyz"}) do
      for c in group:gmatch(".") do digits[c] = tostring(i+1) end
    end
  elseif double or compact[id] then
    local rules, algebra = ConfigList(), config:get_list("speller/algebra")
    if not algebra then return end
    for i = 0, algebra.size-1 do
      local rule = algebra:get_value_at(i)
      local s = rule and rule.value or ""
      if s:match("^xform/") or s:match("^xlit/") then
        rules:append(algebra:get_at(i))
      elseif s:match("^derive/") then
        aliases[s] = true
      end
    end
    projection = Projection()
    projection:load(rules)
  end
  local syl, partial = {}, {}
  local function add(s)
    local code = projection and projection:apply(s, true) or digits and s:gsub(".", digits) or s
    if double and #code ~= 2 then return end
    syl[code] = true
    for i = 1, #code-1 do partial[code:sub(1,i)] = true end
  end
  for s in pairs(syllables) do
    add(s)
    -- 零声母的备用拼法也算合法输入，不能把正确的另一套键位纠掉。
    if aliases["derive/^([aoe].*)$/o$1/"] and s:match("^[aoe]") then add("o"..s) end
    if aliases["derive/^([aoe])([ioun])$/$1$1$2/"] and s:match("^[aoe][ioun]$") then
      add(s:sub(1,1)..s)
    end
    if aliases["derive/Ⓣ$/Ⓥ/"] and s:match("[uv]e$") then syl[s:sub(1,1).."v"] = true end
  end
  if aliases["derive/^([jqxy])u$/$1v/"] then
    for c in ("jqxy"):gmatch(".") do add(c.."v") end
  end
  return {syl=syl, partial=partial, keys=keys, neighbors=neighbors, size=double and 2 or 6,
    initial=tonumber(config:get_string("translator/initial_quality")) or 0}
end

-- 两头分音。每个边界记录最少音节数和相邻音节，用于限定查词范围。
local function split(code, syl, size, step)
  local n = #code
  local map = { [step == 1 and 0 or n] = { count = 0 } }
  for i = (step == 1 and 0 or n), (step == 1 and n or 0), step do
    if map[i] then
      for len = (size == 2 and 2 or 1), size do
        local j = i + len * step
        if j < 0 or j > n then break end
        local s = code:sub(math.min(i,j)+1, math.max(i,j))
        local count = map[i].count+1
        if syl[s] and (not map[j] or map[j].count > count) then map[j] = { count=count, s=s } end
      end
    end
  end
  return map
end

local function edits(code, layout, left, right)
  local syl, size, neighbors = layout.syl, layout.size, layout.neighbors
  local found, list = {}, {}
  local half = size == 2 and left[#code-1]
  for a = half and #code-5 or 0,#code-1 do
    if left[a] then
      -- 交界处两键打反，两个音节要一起还原和查词。
      if not half then
        for cut = a+1,math.min(#code-1,a+size) do
          local l = code:sub(a+1,cut-1)..code:sub(cut+1,cut+1)
          if syl[l] and code:sub(cut,cut) ~= code:sub(cut+1,cut+1) then
            for b = cut+1,math.min(#code,cut+size) do
              local r = code:sub(cut,cut)..code:sub(cut+2,b)
              if right[b] and syl[r] then
                list[#list+1] = { code=code:sub(1,a)..l..r..code:sub(b+1), pair=l..r, at=a,
                  before=left[a].s and left[a].s..l, after=right[b].s and r..right[b].s,
                  count=left[a].count+2+right[b].count, cost=0.2 }
              end
            end
          end
        end
      end
      for b = a+1,math.min(#code,a+size+1) do
        if right[b] then
          local old = code:sub(a+1,b)
          local function add(s, cost)
            if not syl[s] then return end
            if half and b < #code and (cost > 0 or b < #code-1) then return end
            local fixed = code:sub(1,a)..s..code:sub(b+1)
            local row = found[fixed]
            -- 多字母共键时，同一串可能有很多种切法。不要让较早找到的短音节
            -- 遮住完整的长音节（例如九键的 jing 和 ji 分别以 5464 和 54 编码）。
            local count = left[a].count + 1 + right[b].count
            if row and (row.cost < cost or row.cost == cost and
                (row.count < count or row.count == count and #row.s >= #s)) then return end
            if not row then row = {}; found[fixed] = row; list[#list+1] = row end
            row.code, row.cost, row.s = fixed, cost, s
            row.left, row.right = left[a].s, right[b].s
            row.count, row.at = count, a
          end
          for i = 1,#old do
            local head, tail, c = old:sub(1,i-1), old:sub(i+1), old:sub(i,i)
            add(head..tail, (head:sub(-1) == c or tail:sub(1,1) == c) and 0 or 2)
            if #tail > 0 then add(head..tail:sub(1,1)..c..tail:sub(2), 0.2) end
            for _,k in ipairs(neighbors[c]) do add(head..k..tail, 1) end
          end
          if #old < size then
            for i = 0,#old do
              for k in layout.keys:gmatch(".") do add(old:sub(1,i)..k..old:sub(i+1), 2) end
            end
          end
        end
      end
    end
  end
  table.sort(list, function(x,y)
    if x.cost ~= y.cost then return x.cost < y.cost end
    if x.count ~= y.count then return x.count < y.count end
    if x.at ~= y.at then return x.at > y.at end
    return x.code < y.code
  end)
  return list
end

local function query(translator, code)
  local seg = Segment(0,#code)
  seg.tags = Set({"abc"})
  local tr = translator:query(code, seg)
  if tr then
    for c in tr:iter() do
      if c._end == #code then return c end
      break
    end
  end
end

return function(env, code, top, syllables, blocked)
  local schema, ctx = env.engine.schema.schema_id, env.engine.context
  local double = schema:match("^double_pinyin") ~= nil
  if not (double or compact[schema] or schema == "rime_ice" or schema == "luna_pinyin")
      or #code <= (double and 8 or 14) or #code > 64 or ctx.caret_pos ~= #code
      or ctx:get_option("traditionalization") or ctx:get_option("search_single_char")
      or top.type == "user_phrase" then return end
  env.layout = env.layout or layout(env.engine.schema, syllables, double)
  local map = env.layout
  -- 分隔符、九键显式选音（混有字母）以及其他非本键盘编码保持原样。
  if not map or code:find("[^"..map.keys.."]") then return end
  local syl, size, partial = map.syl, map.size, map.partial
  local left = split(code, syl, size, 1)
  if left[#code] then return end
  if not double then
    for i = #code-1,#code-5,-1 do
      if left[i] and partial[code:sub(i+1)] then return end
    end
  end
  local right = split(code, syl, size, -1)
  local list = edits(code, map, left, right)
  if #list == 0 then return end
  env.fix = env.fix or Component.Translator(env.engine, "translator", "script_translator")
  -- 先用相邻音节确认词，再仅对最有把握的一条重查整句。限制单次查询数。
  local best, score
  local multi = compact[schema]
  local cache = {}
  local function check(row, pair)
    if not pair then return end
    -- 同一个词可能来自多种切法，特别是九键。每次按键只查一次。
    local quality = cache[pair]
    if quality == nil then
      local c = query(env.fix, pair)
      quality = c and c.type ~= "sentence" and utf8.len(c.text) == 2 and not blocked(c.text) and c.quality or false
      cache[pair] = quality
    end
    if not quality then return end
    local value = quality - row.cost
    if multi then
      -- script_translator 为覆盖较多按键的候选额外加分。局部词的长度本来
      -- 就不同，扣除覆盖比例后再比较词频，避免冷僻的长编码压过常用词。
      -- 共键输入中重复数字很常见，重复键与相邻颠倒同级，再依次降低邻键、
      -- 任意增删的权重。给词频明显更高的词保留跨级胜出的机会。
      value = (quality - #pair / #code - map.initial) * 0.1 ^ math.floor(row.cost)
    end
    if not score or value > score then score, best = value, row end
  end
  for i = 1,math.min(10,#list) do
    local row = list[i]
    if row.pair then
      check(row, row.pair)
      -- 跨音节打反的两字未必成词。如「一起吃饭」中「起吃」分属前后两个词。
      if multi then check(row, row.before); check(row, row.after) end
    end
    if row.left then check(row, row.left..row.s) end
    if row.right then check(row, row.s..row.right) end
    if not multi and best and row.cost < 1 and (not list[i+1] or list[i+1].cost > row.cost) then break end
  end
  if not best then return end
  local c = query(env.fix, best.code)
  if not c or c.text == top.text or utf8.len(c.text) ~= best.count or blocked(c.text) then return end
  if multi then
    -- 多键方案容易因一个数字重新切分整句。保留错误音节之前已对齐的完整词，
    -- 不把与原首选开头无关的另一句话提到首位。
    local pos, count = 0, 0
    for token in top.preedit:gmatch("[a-z]+") do
      pos = pos + #token
      if pos > best.at or not syl[code:sub(pos-#token+1,pos)] then break end
      count = count + 1
    end
    if count > 1 then
      local a, b = utf8.offset(top.text, count), utf8.offset(c.text, count)
      if not a or not b or top.text:sub(1,a-1) ~= c.text:sub(1,b-1) then return end
    end
  end
  -- 奇数键也可能只是下一字刚打了一半，不能挤掉引擎已有的完整补全。
  return c.text, not (double and left[#code-1])
end
