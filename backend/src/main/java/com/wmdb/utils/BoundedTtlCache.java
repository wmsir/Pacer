package com.wmdb.utils;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 线程安全的有界 LRU + 单条目 TTL 内存缓存工具类
 * <p>
 * 防止恶意或高频请求导致无界 ConcurrentHashMap 内存耗尽 (OOM)。
 * </p>
 */
public class BoundedTtlCache<K, V> {

    private static final class CacheEntry<V> {
        final V value;
        final long expireAtMillis;

        CacheEntry(V value, long expireAtMillis) {
            this.value = value;
            this.expireAtMillis = expireAtMillis;
        }

        boolean isExpired(long now) {
            return now > expireAtMillis;
        }
    }

    private final int maxSize;
    private final long defaultTtlMillis;
    private final LinkedHashMap<K, CacheEntry<V>> map;
    private long opCounter = 0L;

    public BoundedTtlCache(int maxSize, long defaultTtlMillis) {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be positive");
        }
        if (defaultTtlMillis <= 0) {
            throw new IllegalArgumentException("defaultTtlMillis must be positive");
        }
        this.maxSize = maxSize;
        this.defaultTtlMillis = defaultTtlMillis;
        this.map = new LinkedHashMap<>(Math.min(maxSize, 256), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, CacheEntry<V>> eldest) {
                return size() > BoundedTtlCache.this.maxSize;
            }
        };
    }

    public synchronized void put(K key, V value) {
        put(key, value, defaultTtlMillis);
    }

    public synchronized void put(K key, V value, long ttlMillis) {
        if (key == null || value == null) {
            return;
        }
        long ttl = ttlMillis > 0 ? ttlMillis : defaultTtlMillis;
        long now = System.currentTimeMillis();
        maybeEvictExpired(now);
        map.put(key, new CacheEntry<>(value, now + ttl));
    }

    /**
     * 仅当键不存在或已过期时写入，原子返回 true 表示写入成功、false 表示键仍有效存在。
     */
    public synchronized boolean putIfAbsent(K key, V value, long ttlMillis) {
        if (key == null || value == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        maybeEvictExpired(now);
        CacheEntry<V> existing = map.get(key);
        if (existing != null && !existing.isExpired(now)) {
            return false;
        }
        long ttl = ttlMillis > 0 ? ttlMillis : defaultTtlMillis;
        map.put(key, new CacheEntry<>(value, now + ttl));
        return true;
    }

    public synchronized V get(K key) {
        if (key == null) {
            return null;
        }
        CacheEntry<V> entry = map.get(key);
        if (entry == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (entry.isExpired(now)) {
            map.remove(key);
            return null;
        }
        return entry.value;
    }

    public synchronized boolean containsKey(K key) {
        return get(key) != null;
    }

    public synchronized V remove(K key) {
        if (key == null) {
            return null;
        }
        CacheEntry<V> removed = map.remove(key);
        return removed != null ? removed.value : null;
    }

    public synchronized V merge(K key, V value, long ttlMillis, BiFunction<V, V, V> remapper) {
        if (key == null || value == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        maybeEvictExpired(now);
        CacheEntry<V> existing = map.get(key);
        V nextVal;
        long nextExpire = now + (ttlMillis > 0 ? ttlMillis : defaultTtlMillis);
        if (existing != null && !existing.isExpired(now)) {
            nextVal = remapper.apply(existing.value, value);
            nextExpire = Math.max(existing.expireAtMillis, nextExpire);
        } else {
            nextVal = value;
        }
        if (nextVal == null) {
            map.remove(key);
        } else {
            map.put(key, new CacheEntry<>(nextVal, nextExpire));
        }
        return nextVal;
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        evictExpired(System.currentTimeMillis());
        return map.size();
    }

    /**
     * 返回当前未过期条目的只读快照（用于按租户前缀遍历而不暴露内部锁）
     */
    public synchronized Map<K, V> snapshot() {
        long now = System.currentTimeMillis();
        evictExpired(now);
        Map<K, V> copy = new LinkedHashMap<>(map.size());
        for (Map.Entry<K, CacheEntry<V>> e : map.entrySet()) {
            copy.put(e.getKey(), e.getValue().value);
        }
        return copy;
    }

    private void maybeEvictExpired(long now) {
        if ((++opCounter & 0xFFL) == 0L || map.size() >= maxSize) {
            evictExpired(now);
        }
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<K, CacheEntry<V>>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().isExpired(now)) {
                it.remove();
            }
        }
    }
}
