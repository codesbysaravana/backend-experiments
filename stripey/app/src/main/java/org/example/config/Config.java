package org.example.config;

import java.net.URI;

import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

public class Config {

    private static final String REDIS_URL = System.getenv("REDIS_UPSTASH_KEY");
    public static final String STRIPE_SECRET_KEY = System.getenv("STRIPE_SECRET_KEY");
    private static final JedisPool JEDIS_POOL;

    static {
        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(20); // upto 20 concurrent Redis connections
        poolConfig.setMaxIdle(10);
        poolConfig.setMinIdle(2);

        JEDIS_POOL = new JedisPool(poolConfig, URI.create(REDIS_URL));
    }

    public static JedisPool getJedisPool() {
        return JEDIS_POOL;
    }
}
