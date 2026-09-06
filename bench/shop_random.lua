-- 随机 ID 1~10000（全存在）。为每个 wrk 线程设置不同种子，避免线程间请求序列完全相同。
local nextThreadId = 0

function setup(thread)
   thread:set("threadId", nextThreadId)
   nextThreadId = nextThreadId + 1
end

function init(args)
   math.randomseed(os.time() + threadId * 1000003)
end

request = function()
   local id = math.random(1, 10000)
   return wrk.format("GET", "/shop/" .. id)
end
