-- 在 matcher 之后、abc_segmentor 之前合并带数字的型号和个人词条。
-- 其余输入仍由方案处理，保留网址、邮箱和九键等各自的分段规则。
local core = require("ifb_learn")
local mixed = require("ifb_mixed")

return function(segmentation, env)
  if segmentation:get_current_start_position() ~= 0 then return true end
  local input = segmentation.input or ""
  if not input:find("%d") then return true end
  local model = mixed.supported(env.engine.schema.schema_id) and mixed.numeric(input)
  if not model and not (core.has_completion_prefix and core.has_completion_prefix(input:lower())) then
    return true
  end
  local seg = Segment(0, #input)
  seg.tags = Set({ "ifb_learn" })
  segmentation:add_segment(seg)
  return false
end
