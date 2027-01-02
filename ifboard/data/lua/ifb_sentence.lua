-- 只查不能完整分音的长句。沿用当前 script_translator 的词库、用户词频和
-- 造句模型，不向正在编辑的 context 发送按键或改写 input。
local pinyin = require("ifb_pinyin")
local compact = pinyin.compact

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

return function(env, code, top, blocked)
  local schema, ctx = env.engine.schema.schema_id, env.engine.context
  local double = schema:match("^double_pinyin") ~= nil
  if not (double or compact[schema] or schema == "rime_ice" or schema == "luna_pinyin")
      or #code <= (double and 8 or 14) or #code > 64 or ctx.caret_pos ~= #code
      or ctx:get_option("traditionalization") or ctx:get_option("search_single_char")
      or top.type == "user_phrase" then return end
  local map = pinyin.layout(env)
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
  -- 先用相邻音节确认词，再仅对最有把握的一条重查整句。限制单次查询数。
  local best, score
  local multi = compact[schema]
  local cache = {}
  local function check(row, pair)
    if not pair then return end
    -- 同一个词可能来自多种切法，特别是九键。每次按键只查一次。
    local quality = cache[pair]
    if quality == nil then
      local c = pinyin.query(env, pair)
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
  local c = pinyin.query(env, best.code)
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
