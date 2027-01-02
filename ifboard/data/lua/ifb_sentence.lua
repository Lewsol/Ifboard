-- Windows 实体键盘：只查不能完整分音的长句。沿用当前 script_translator 的词库、
-- 用户词频和造句模型，不向正在编辑的 context 发送按键或改写 input。
local fly, partial = {}, {}
local function init(syllables)
  local finals = {}
  for s, key in ("ai d ei w ui v ao c ou z iu q ie p ve t ue t an j en f in b un y ang h eng g ing k ong s ia x ua x uo o iao n ian m uan r uai k iang l uang l iong s"):gmatch("(%a+) (%a)") do
    finals[s] = key
  end
  local zero = { a="aa", o="oo", e="ee", ai="ai", ei="ei", ao="ao", ou="ou", an="an", en="en", ang="ah", eng="eg", er="er" }
  for s in pairs(syllables) do
    for i = 1, #s-1 do partial[s:sub(1,i)] = true end
    local p = s:gsub("^zh","v"):gsub("^ch","i"):gsub("^sh","u")
    fly[zero[s] or (p:sub(1,1) .. (finals[p:sub(2)] or p:sub(2)))] = true
  end
end

local neighbors = {}
do
  local pos = {}
  for row, keys in ipairs({"qwertyuiop","asdfghjkl","zxcvbnm"}) do
    for i = 1,#keys do pos[keys:sub(i,i)] = { i + (row - 1) * 0.5, row } end
  end
  for c, p in pairs(pos) do
    neighbors[c] = {}
    for key, q in pairs(pos) do
      if key ~= c and (p[1]-q[1])^2 + (p[2]-q[2])^2 <= 1.25 then
        table.insert(neighbors[c], key)
      end
    end
  end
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

local function edits(code, syl, size, left, right)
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
            if row and row.cost <= cost then return end
            if not row then row = {}; found[fixed] = row; list[#list+1] = row end
            row.code, row.cost, row.s = fixed, cost, s
            row.left, row.right = left[a].s, right[b].s
            row.count, row.at = left[a].count + 1 + right[b].count, a
          end
          for i = 1,#old do
            local head, tail, c = old:sub(1,i-1), old:sub(i+1), old:sub(i,i)
            add(head..tail, (head:sub(-1) == c or tail:sub(1,1) == c) and 0 or 2)
            if #tail > 0 then add(head..tail:sub(1,1)..c..tail:sub(2), 0.2) end
            for _,k in ipairs(neighbors[c]) do add(head..k..tail, 1) end
          end
          if #old < size then
            for i = 0,#old do
              for k = 97,122 do add(old:sub(1,i)..string.char(k)..old:sub(i+1), 2) end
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
  local double = schema == "double_pinyin_flypy"
  if (not double and schema ~= "rime_ice") or #code <= (double and 8 or 14) or #code > 64
      or ctx.caret_pos ~= #code or not code:match("^[a-z]+$") or ctx:get_option("traditionalization")
      or ctx:get_option("search_single_char") or top.type == "user_phrase" then return end
  if not next(fly) then init(syllables) end
  local syl, size = double and fly or syllables, double and 2 or 6
  local left = split(code, syl, size, 1)
  if left[#code] then return end
  if not double then
    for i = #code-1,#code-5,-1 do
      if left[i] and partial[code:sub(i+1)] then return end
    end
  end
  local right = split(code, syl, size, -1)
  local list = edits(code, syl, size, left, right)
  if #list == 0 then return end
  env.fix = env.fix or Component.Translator(env.engine, "translator", "script_translator")
  -- 先用相邻音节确认词，再仅对最有把握的一条重查整句。限制单次查询数。
  local best, score
  local function check(row, pair)
    local c = query(env.fix, pair)
    if not c or c.type == "sentence" or utf8.len(c.text) ~= 2 or blocked(c.text) then return end
    local value = c.quality - row.cost
    if not score or value > score then score, best = value, row end
  end
  for i = 1,math.min(10,#list) do
    local row = list[i]
    if row.pair then check(row, row.pair) end
    if row.left then check(row, row.left..row.s) end
    if row.right then check(row, row.s..row.right) end
    if best and row.cost < 1 then break end
  end
  if not best then return end
  local c = query(env.fix, best.code)
  if not c or c.text == top.text or utf8.len(c.text) ~= best.count or blocked(c.text) then return end
  -- 奇数键也可能只是下一字刚打了一半，不能挤掉引擎已有的完整补全。
  return c.text, not (double and left[#code-1])
end
