-- Ifboard（安卓）：长按候选「忘记词汇」时，先于 Rime 的词典处理英文词、表情和词库自带的词。
-- 还有「参考刚打的字」（ifb_context.lua）。具体做法见 ifb_learn.lua。电脑上由 ifb_learn_processor 负责。
local core = require("ifb_learn")
local mixed = require("ifb_mixed")
local context = require("ifb_context")

local function init(env)
  env.conn = env.engine.context.delete_notifier:connect(function(ctx)
    local clear_only = env.clear_only
    env.clear_only = nil
    core.on_delete_first(ctx, clear_only)
  end)
  context.init(env)
end

-- 与 CandidateCommand.kt 配对。普通候选用全局序号，纠错和滑行备选没有引擎序号，另传 UTF-8。
local BASE, STEP = 0x0F100000, 0x10000
local function func(key, env)
  local n = key.keycode - BASE
  if n >= 0 and n < 16 * STEP then
    if key:release() then return 1 end
    env.clear_only = nil
    local op, arg = math.floor(n / STEP), n % STEP
    if op == 7 then
      if arg == 256 then
        -- 安卓刚修改了个人词库，立即刷新当前候选。
        core.refresh()
        env.engine.context:refresh_non_confirmed_composition()
      elseif arg == 257 then
        -- 只让下一次删除交给 Rime 清词频，不把普通词加入屏蔽表。
        env.clear_only = true
      else
        -- 符号页的数字只能续写型号，不能把普通拼音当成按序号选字。
        mixed.push(env, key, arg)
      end
    elseif op == 0 then
      if arg == 256 then env.extra = ""
      elseif arg < 256 and env.extra and #env.extra < 512 then env.extra = env.extra .. string.char(arg)
      else env.extra = nil end
    else
      local extra = env.extra
      env.extra = nil
      -- 实体键盘的悬浮候选窗给的是当前页内序号。
      if op >= 8 then
        local seg = env.engine.context.composition:back()
        local size = env.engine.schema.page_size
        if not seg or not size or size < 1 then return 1 end
        arg = arg + seg.selected_index - seg.selected_index % size
        op = op - 8
      end
      core.adjust(env, op, arg, extra)
    end
    return 1
  end
  env.extra = nil
  if not key:release() then env.clear_only = nil end
  context.before_key(env)
  if mixed.push(env, key) then return 1 end
  return 2
end

local function fini(env)
  if env.conn then env.conn:disconnect() end
  env.conn = nil
  context.fini(env)
end

return { init = init, func = func, fini = fini }
