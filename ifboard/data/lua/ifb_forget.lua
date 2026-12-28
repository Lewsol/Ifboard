-- Ifboard（安卓）：长按候选「忘记词汇」时，先于 Rime 的词典处理英文词、表情和词库自带的词。
-- 顺便接上隐私模式（ifb_private.lua）。
-- 还有「参考刚打的字」（ifb_context.lua）。具体做法见 ifb_learn.lua。电脑上由 ifb_learn_processor 负责。
local core = require("ifb_learn")
local private = require("ifb_private")
local context = require("ifb_context")

local function init(env)
  env.conn = env.engine.context.delete_notifier:connect(function(ctx) core.on_delete_first(ctx) end)
  env.private = private.connect(env.engine.context)
  context.init(env)
end

local function func(_, env)
  context.before_key(env)
  return 2
end

local function fini(env)
  if env.conn then env.conn:disconnect() end
  env.conn = nil
  if env.private then env.private:disconnect() end
  env.private = nil
  context.fini(env)
end

return { init = init, func = func, fini = fini }
