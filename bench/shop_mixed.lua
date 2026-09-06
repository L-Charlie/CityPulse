-- 面试主场景：80% 热点、15% 长尾有效 ID、5% 不存在 ID。
local nextThreadId = 0

function setup(thread)
   thread:set("threadId", nextThreadId)
   nextThreadId = nextThreadId + 1
end

function init(args)
   math.randomseed(os.time() + threadId * 1000003)
end

request = function()
   local bucket = math.random(1, 100)
   local id
   if bucket <= 80 then
      id = math.random(1, 100)
   elseif bucket <= 95 then
      id = math.random(101, 10000)
   else
      id = math.random(10001, 20000)
   end
   return wrk.format("GET", "/shop/" .. id)
end
