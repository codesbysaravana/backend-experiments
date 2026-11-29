package org.example.config;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

public class Config {

    public static final String STRIPE_SECRET_KEY = getSetting("STRIPE_SECRET_KEY", "");
    private static final String REDIS_URL = getSetting("REDIS_UPSTASH_KEY", "redis://localhost:6379");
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

    /**
     * Reads from System environment first; falls back to parsing local .env file.
     */
    private static String getSetting(String key, String fallback) {
        String val = System.getenv(key);
        if (val != null && !val.isBlank()) {
            return val;
        }

        // Try reading from .env in current directory or parent directory
        Path[] possiblePaths = new Path[]{
            Paths.get(".env"),
            Paths.get("../.env"),
            Paths.get("../../.env")
        };

        for (Path p : possiblePaths) {
            if (Files.exists(p)) {
                try {
                    List<String> lines = Files.readAllLines(p);
                    for (String line : lines) {
                        line = line.trim();
                        if (line.startsWith(key + "=")) {
                            return line.substring((key + "=").length()).trim();
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return fallback;
    }
}
