-- 方案、原始编码、词、位置、消耗的编码长度、版本（毫秒），Tab 分隔。
-- 位置从 1 起，-1 只对此编码隐藏，0 撤销。保留撤销记录，离线设备才能合并。
-- 读写约定与两端 CandidateOrder 一致。引擎只追加，管理和同步时压缩为每词一行。
local M = {}
local cache, checked, contents = {}, nil, nil

local function path()
  return rime_api.get_user_data_dir() .. "/ifb_candidates.txt"
end

local function group(env)
  local ctx = env.engine.context
  local seg = ctx.composition:back()
  local code = ctx.input or ""
  local schema = env.engine.schema and env.engine.schema.schema_id
  if not schema or not seg or seg.start ~= 0 or seg._end ~= #code
      or #code == 0 or #code > 128 or code:find("[%c]") then return end
  return schema .. "\t" .. code, seg, code
end

local function reload(force)
  local now = os.time()
  if not force and checked == now then return end
  checked = now
  local f = io.open(path(), "rb")
  local data = f and f:read("*a") or ""
  if f then f:close() end
  if data == contents then return end
  contents, cache = data, {}
  for line in data:gsub("^\239\187\191", ""):gmatch("[^\r\n]+") do
    local schema, code, text, pos, span, rev =
      line:match("^([^\t]+)\t([^\t]+)\t([^\t]+)\t(%-?%d+)\t(%d+)\t(%d+)$")
    pos, span, rev = tonumber(pos), tonumber(span), tonumber(rev)
    if pos and pos >= -1 and pos <= 65536 and span > 0 and span <= #code
        and rev > 0 and rev < 9007199254740991 and utf8.len(text) then
      local key = schema .. "\t" .. code
      local rows = cache[key] or {}
      cache[key] = rows
      local old = rows[text]
      if not old or rev > old.rev or (rev == old.rev and
          ((pos == 0 and old.pos ~= 0) or (old.pos ~= 0 and pos < old.pos) or
              (pos == old.pos and span < old.span))) then
        rows[text] = { text = text, pos = pos, span = span, rev = rev }
      end
    end
  end
end

local function ordered(rows, blocked)
  local list = {}
  for _, r in pairs(rows) do
    if r.pos > 0 and not blocked(r.text) then list[#list + 1] = r end
  end
  table.sort(list, function(a, b)
    if a.pos ~= b.pos then return a.pos < b.pos end
    if a.rev ~= b.rev then return a.rev > b.rev end
    return a.text < b.text
  end)
  return list
end

-- 最后一步再调序，覆盖词频、个人补全和中英文自动首选。普通编码完全走原来的惰性输出。
function M.output(env, blocked)
  local key = group(env)
  if not key then return yield end
  reload(false)
  local rows = cache[key]
  if not rows then return yield end
  local fixed = ordered(rows, blocked)
  local found, pending = {}, {}
  local at, count = 1, 0
  local function give(all)
    while fixed[at] and (all or fixed[at].pos <= count + 1) do
      local r = fixed[at]
      local cand = found[r.text]
      -- 保留真实候选的词频、读音和分段。深页或另一台设备词典里没有时按原来的长度补出。
      if cand then
        cand = ShadowCandidate(cand, cand.type, cand.text, "↑" .. (cand.comment or ""))
      else
        cand = Candidate("ifb_fixed", 0, r.span, r.text, "↑")
      end
      yield(cand)
      at, count = at + 1, count + 1
    end
  end
  local function flush()
    if #pending == 0 then return end
    for _, c in ipairs(pending) do
      give(false)
      yield(c)
      count = count + 1
    end
    pending = {}
  end
  local function put(cand)
    local r = rows[cand.text]
    if r and r.pos ~= 0 then
      if r.pos > 0 and cand._end == r.span then found[r.text] = cand end
      return
    end
    if fixed[at] and fixed[at].pos <= count + 1 and not found[fixed[at].text] and #pending < 16 then
      pending[#pending + 1] = cand
      return
    end
    flush()
    give(false)
    yield(cand)
    count = count + 1
  end
  return put, function() flush(); give(true) end
end

local function save(key, rows, text, span, pos, index, blocked)
  local rev = os.time() * 1000
  for _, r in pairs(rows) do rev = math.max(rev, r.rev + 1) end
  local lines = {}
  local function write(word, length, rank)
    lines[#lines + 1] = table.concat({key, word, rank, length, rev}, "\t") .. "\n"
  end
  -- 移动一位时，若相邻位置也固定了，交换两项。重复置顶只写新首选，旧首选自然顺延。
  if index then
    local slot = 0
    for _, r in ipairs(ordered(rows, blocked)) do
      slot = math.max(slot + 1, r.pos)
      local target = slot == pos and index + 1 or slot
      if r.text ~= text and r.pos ~= target then write(r.text, r.span, target) end
    end
  end
  write(text, span, pos)
  local f = io.open(path(), "ab")
  if not f then return false end
  local ok = f:write(table.concat(lines))
  local closed = f:close()
  if not ok or not closed then return false end
  reload(true)
  return true
end

-- op 与安卓 CandidateCommand 对应。index 是引擎全局序号，extra 是仅在手机上生成的纠错/滑行词。
function M.act(env, core, op, index, extra)
  local key, seg, code = group(env)
  if not key or not seg.menu then return false end
  local ctx = env.engine.context
  local keyboard = index == nil
  if keyboard then index = seg.selected_index end
  local cand = not extra and seg:get_candidate_at(index)
  local text = extra or (cand and cand.text)
  if not text or text == "" or text:find("[%c]") or not utf8.len(text) then return false end
  local span = extra and #code or cand._end
  if span < 1 or span > #code then return false end
  local highlight
  if op == 6 then
    if not core.add_phrase(code, text) then return false end
  elseif op == 7 then
    if utf8.len(text) < 2 then return false end
    ctx:set_property("ifb_split", text)
  else
    reload(true)
    local rows = cache[key] or {}
    local pos, move
    if op == 1 then pos = 1
    elseif op == 2 then
      if not rows[text] or rows[text].pos == 0 then return false end
      pos = 0
    elseif op == 3 and index > 0 then pos, move = index, index
    elseif op == 4 and index < 65535 then pos, move = index + 2, index
    elseif op == 5 then pos = -1
    else return false end
    if not save(key, rows, text, span, pos, move, core.is_blocked) then return false end
    if keyboard and move then highlight = pos - 1 end
  end
  seg.selected_index = 0
  ctx:refresh_non_confirmed_composition()
  -- 连续按快捷键时跟随刚移动的词。最后一项不能再往后移，仍停在原处。
  if highlight then
    local updated = ctx.composition:back()
    if updated and updated.menu then
      local moved = updated:get_candidate_at(highlight)
      if moved and moved.text == text then updated.selected_index = highlight
      elseif not moved then updated.selected_index = index end
    end
  end
  return true
end

return M
