-- 随机 ID 1~20000（50% 不存在，用于穿透验证）。每线程使用不同随机种子。
local nextThreadId = 0

function setup(thread)
   thread:set("threadId", nextThreadId)
   nextThreadId = nextThreadId + 1
end

function init(args)
   math.randomseed(os.time() + threadId * 1000003)
end

request = function()
   local id = math.random(1, 20000)
   return wrk.format("GET", "/shop/" .. id)
end
