package dev.agentworkbench.service;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Distributed lock backed by Redis SET NX PX + Lua atomic compare-and-delete unlock,
 * with automatic striped ReentrantLock fallback when app.redis.enabled=false (dev/test).
 */
@Service
public class DistributedLockService {
    private static final Logger log = LoggerFactory.getLogger(DistributedLockService.class);
    private static final int STRIPE_COUNT = 256;
    private static final String UNLOCK_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) "
                    + "else return 0 end";

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final boolean redisEnabled;
    private final long lockTtlMs;
    private final long lockWaitMs;
    private final ReentrantLock[] localStripes;
    private final DefaultRedisScript<Long> unlockScript;

    public DistributedLockService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            @Value("${app.redis.enabled:false}") boolean redisEnabled,
            @Value("${app.redis.lock-ttl-ms:10000}") long lockTtlMs,
            @Value("${app.redis.lock-wait-ms:5000}") long lockWaitMs) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.redisEnabled = redisEnabled;
        this.lockTtlMs = Math.max(1_000L, lockTtlMs);
        this.lockWaitMs = Math.max(200L, lockWaitMs);
        this.localStripes = new ReentrantLock[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.localStripes[i] = new ReentrantLock(true);
        }
        this.unlockScript = new DefaultRedisScript<>(UNLOCK_LUA, Long.class);
    }

    public boolean isRedisEnabled() {
        return redisEnabled && redisTemplateProvider.getIfAvailable() != null;
    }

    public <T> T executeWithLock(String lockKey, Supplier<T> action) {
        String namespacedKey = "lock:" + lockKey;
        if (isRedisEnabled()) {
            StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
            if (redis != null) {
                return executeWithRedisLock(redis, namespacedKey, action);
            }
        }
        return executeWithLocalLock(namespacedKey, action);
    }

    public void executeWithLockVoid(String lockKey, Runnable action) {
        executeWithLock(lockKey, () -> {
            action.run();
            return null;
        });
    }

    private <T> T executeWithRedisLock(StringRedisTemplate redis, String lockKey, Supplier<T> action) {
        String token = UUID.randomUUID().toString();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lockWaitMs);
        boolean acquired = false;
        try {
            while (System.nanoTime() < deadline) {
                Boolean ok = redis.opsForValue().setIfAbsent(lockKey, token, Duration.ofMillis(lockTtlMs));
                if (Boolean.TRUE.equals(ok)) {
                    acquired = true;
                    break;
                }
                Thread.sleep(10L);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while acquiring distributed lock: " + lockKey, interrupted);
        } catch (RuntimeException redisError) {
            log.warn("Redis lock unavailable for {}, falling back to local striped lock: {}", lockKey, redisError.getMessage());
            return executeWithLocalLock(lockKey, action);
        }

        if (!acquired) {
            throw new IllegalStateException("Could not acquire distributed lock within timeout for " + lockKey);
        }

        try {
            return action.get();
        } finally {
            releaseRedisLock(redis, lockKey, token);
        }
    }

    private void releaseRedisLock(StringRedisTemplate redis, String lockKey, String token) {
        try {
            redis.execute(unlockScript, Collections.singletonList(lockKey), token);
        } catch (RuntimeException error) {
            log.warn("Failed to release Redis lock {}: {}", lockKey, error.getMessage());
        }
    }

    private <T> T executeWithLocalLock(String lockKey, Supplier<T> action) {
        ReentrantLock stripe = localStripes[Math.floorMod(lockKey.hashCode(), STRIPE_COUNT)];
        try {
            if (!stripe.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timed out acquiring local lock for " + lockKey);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while acquiring local lock: " + lockKey, interrupted);
        }
        try {
            return action.get();
        } finally {
            stripe.unlock();
        }
    }
}
