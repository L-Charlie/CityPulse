-- 100 个热点商铺：用于测量 Caffeine 热命中下的应用容量上限。
local nextThreadId = 0

function setup(thread)
   thread:set("threadId", nextThreadId)
   nextThreadId = nextThreadId + 1
end

function init(args)
   math.randomseed(os.time() + threadId * 1000003)
end

request = function()
   local id = math.random(1, 100)
   return wrk.format("GET", "/shop/" .. id)
end
