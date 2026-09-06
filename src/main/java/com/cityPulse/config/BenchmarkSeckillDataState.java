package com.cityPulse.config;

import lombok.Getter;
import org.springframework.stereotype.Component;

/** Tracks whether benchmark tokens have been fully and atomically published. */
@Getter
@Component
public class BenchmarkSeckillDataState {

    private volatile boolean ready;
    private volatile int tokenCount;
    private volatile String tokenFile;

    public void reset() {
        ready = false;
        tokenCount = 0;
        tokenFile = null;
    }

    public void markTokensPublished(int count, String file) {
        tokenCount = count;
        tokenFile = file;
    }

    public void markReady() {
        if (tokenCount <= 0 || tokenFile == null) {
            throw new IllegalStateException("压测 Token 尚未发布，不能标记就绪");
        }
        ready = true;
    }
}
