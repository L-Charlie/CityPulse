-- 固定热点 key：专门验证缓存击穿合并，不要用随机 1~10000 的脚本替代。
local shopId = os.getenv("SHOP_ID") or "1"

request = function()
   return wrk.format("GET", "/shop/" .. shopId)
end
