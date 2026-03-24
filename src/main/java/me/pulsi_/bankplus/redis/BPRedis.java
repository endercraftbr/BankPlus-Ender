package me.pulsi_.bankplus.redis;

import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.values.ConfigValues;
import org.bukkit.Bukkit;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.exceptions.JedisConnectionException;

public class BPRedis {

    private JedisPool pool;
    private JedisPubSub mainSubscriber;

    public void connect() {
        if (!ConfigValues.isMultiInstanceEnabled() || !ConfigValues.isRedisEnabled()) {
            return;
        }

        try {
            JedisPoolConfig poolConfig = new JedisPoolConfig();
            poolConfig.setMaxTotal(8);
            poolConfig.setMaxIdle(8);
            poolConfig.setMinIdle(1);
            poolConfig.setTestOnBorrow(true);
            poolConfig.setTestOnReturn(true);
            poolConfig.setTestWhileIdle(true);

            String host = ConfigValues.getRedisHost();
            int port = ConfigValues.getRedisPort();
            String password = ConfigValues.getRedisPassword();

            if (password != null && !password.isEmpty()) {
                pool = new JedisPool(poolConfig, host, port, 2000, password);
            } else {
                pool = new JedisPool(poolConfig, host, port, 2000);
            }

            // Test connection
            try (Jedis jedis = pool.getResource()) {
                jedis.ping();
                BankPlus.INSTANCE().getLogger().info("Successfully connected to Redis Server.");
            }

            startSubscribers();

        } catch (Exception e) {
            BankPlus.INSTANCE().getLogger().severe("Failed to connect to Redis server!");
            e.printStackTrace();
            disconnect();
        }
    }

    public void disconnect() {
        if (mainSubscriber != null) {
            try {
                mainSubscriber.unsubscribe();
            } catch (Exception ignored) {
            }
        }

        if (pool != null) {
            if (!pool.isClosed()) {
                pool.close();
            }
            pool = null;
        }
    }

    public void publish(String channel, String message) {
        if (pool == null || pool.isClosed())
            return;

        Bukkit.getScheduler().runTaskAsynchronously(BankPlus.INSTANCE(), () -> {
            try (Jedis jedis = pool.getResource()) {
                jedis.publish(channel, message);
            } catch (JedisConnectionException e) {
                BankPlus.INSTANCE().getLogger()
                        .warning("Could not publish redis message to " + channel + ": " + e.getMessage());
            }
        });
    }

    // Subscribe asynchronously so it doesn't block the main thread
    private void startSubscribers() {
        Bukkit.getScheduler().runTaskAsynchronously(BankPlus.INSTANCE(), () -> {
            boolean broken = false;
            while (pool != null && !pool.isClosed() && !broken) {
                try (Jedis jedis = pool.getResource()) {
                    mainSubscriber = new RedisMessageListener();
                    // Subscribing to our main channels
                    jedis.subscribe(mainSubscriber, "bankplus:balance_update", "bankplus:interest",
                            "bankplus:interest_reply", "bankplus:interest_event");
                } catch (JedisConnectionException e) {
                    BankPlus.INSTANCE().getLogger()
                            .warning("Redis connection lost. Attempting to reconnect in 5 seconds...");
                    try {
                        Thread.sleep(5000L);
                    } catch (InterruptedException ex) {
                        broken = true;
                    }
                } catch (Exception e) {
                    BankPlus.INSTANCE().getLogger().severe("Error in Redis Subscriber thread: " + e.getMessage());
                    broken = true;
                }
            }
        });
    }

    public boolean isConnected() {
        return pool != null && !pool.isClosed();
    }
}
