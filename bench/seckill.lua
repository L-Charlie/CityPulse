local tokens = {}
local voucherId = os.getenv("VOUCHER_ID") or "10"
local threadCount = tonumber(os.getenv("WRK_THREADS") or "4")
local nextThreadId = 0
local cursor = 1

function setup(thread)
    thread:set("threadId", nextThreadId)
    nextThreadId = nextThreadId + 1
end

function init(args)
    local file = io.open("/mnt/c/workspace4idea/hm-dianping/tokens.txt", "r")
    if not file then
        file = io.open("tokens.txt", "r")
    end
    if file then
        for line in file:lines() do
            table.insert(tokens, line)
        end
        file:close()
    end
    cursor = threadId + 1
    print("Loaded " .. #tokens .. " tokens, voucherId=" .. voucherId .. ", threadId=" .. threadId)
end

request = function()
    -- 各线程按步长遍历不同 token，避免有放回随机抽样导致末尾用户几乎抽不到。
    local token = tokens[cursor]
    cursor = cursor + threadCount
    if cursor > #tokens then
        cursor = threadId + 1
    end
    wrk.headers["authorization"] = token
    return wrk.format("POST", "/voucher-order/seckill/" .. voucherId)
end
