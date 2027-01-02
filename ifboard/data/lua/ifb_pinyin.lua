-- 按当前输入方案判断完整音节。长句纠错和中英混输共用相同的键位、词库和用户词频。
local SYLLABLES = {}
do
  local list = "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo e ei en eng er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo"
  for s in string.gmatch(list, "%S+") do SYLLABLES[s] = true end
end

local function boundaries(code, syllables, size)
  local seen = { [0]=true }
  for i = 1,#code do
    for j = i-1,math.max(0,i-size),-1 do
      if seen[j] and syllables[code:sub(j+1,i)] then seen[i] = true; break end
    end
  end
  return seen
end

local function complete(code, map)
  return boundaries(code, map.syl, map.size)[#code]
end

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
local function layout(env)
  if env.layout then return env.layout end
  local schema = env.engine.schema
  local double = schema.schema_id:match("^double_pinyin") ~= nil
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
  for s in pairs(SYLLABLES) do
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
  env.layout = {syl=syl, partial=partial, keys=keys, neighbors=neighbors, size=double and 2 or 6,
    initial=tonumber(config:get_string("translator/initial_quality")) or 0}
  return env.layout
end

local function query(env, code)
  env.fix = env.fix or Component.Translator(env.engine, "translator", "script_translator")
  local seg = Segment(0,#code)
  seg.tags = Set({"abc"})
  local tr = env.fix:query(code, seg)
  if tr then
    for c in tr:iter() do
      if c._end == #code then return c end
      break
    end
  end
end

return { layout = layout, query = query, compact = compact,
         syllables = SYLLABLES, boundaries = boundaries, complete = complete }
