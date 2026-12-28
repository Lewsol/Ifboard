-- Ifboard：「参考刚打的字」。用户目录里有 ifb_context 这个文件时，排候选会看刚上屏的那段字（要装了语法模型才有作用）。
-- 引擎造翻译器之前先跑这里，所以直接改内存里的方案设置，不写进 *.custom.yaml：不用重新部署，也不会跟着设置同步到别的设备。
-- 文件里写着第几个输入框，数字变了就是换了输入框，前面打的字不能再拿来参考。隔了很久没打字也一样。
local M = {}
local STALE = 60 -- 秒

local function read()
  local f = io.open(rime_api.get_user_data_dir() .. "/ifb_context", "r")
  if not f then return nil end
  local s = f:read("a")
  f:close()
  return s or ""
end

--- 处理器的 init 里调
function M.init(env)
  env.field = nil
  if not read() then return end
  env.field = ""
  env.last_commit = 0
  pcall(function() env.engine.schema.config:set_bool("translator/contextual_suggestions", true) end)
  env.context_conn = env.engine.context.commit_notifier:connect(function() env.last_commit = os.time() end)
end

--- 处理器每次按键时调；只在开始打一个新词时看一眼
function M.before_key(env)
  if not env.field then return end
  local ctx = env.engine.context
  if ctx:is_composing() then return end
  local now = read() or ""
  if ctx.commit_history:empty() then
    env.field = now -- 前面还没打过字：记住是哪个输入框就行，不然头一个词会被当成换了输入框，白白清掉
    return
  end
  if now == env.field and os.time() - env.last_commit < STALE then return end
  env.field = now
  ctx.commit_history:clear()
end

function M.fini(env)
  if env.context_conn then env.context_conn:disconnect() end
  env.context_conn = nil
end

return M
